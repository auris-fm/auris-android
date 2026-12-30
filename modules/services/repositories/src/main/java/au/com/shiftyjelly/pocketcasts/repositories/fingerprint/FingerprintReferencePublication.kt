package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager.TimeMappingEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * The active mapping's published state: the snapshot lists readers consult, and the provenance
 * object backing [activeReference]. The accumulator is mutated by [FingerprintTimingManager]
 * under its lock; everything a reader sees goes through the @Volatile fields here.
 *
 * The mapping entries, the episode they belong to and the digest of the reference bytes they were
 * built against are published TOGETHER in one immutable object, so a reader can never combine one
 * map's position with another map's provenance: a reset or rebind replaces the published object
 * wholesale.
 */
class FingerprintReferencePublication {

    /**
     * The immutable publication backing [activeReference]: the mapping entries are published
     * TOGETHER with the episode and digest they belong to. A reset/rebind replaces this object
     * wholesale.
     */
    internal data class PublishedReference(
        val playbackToReference: List<TimeMappingEntry>,
        val episodeUuid: String?,
        val referenceVersion: String?,
    )

    /**
     * One consistent snapshot of the active reference: episode, digest and matched position read
     * from the SAME immutable publication. Reading matched position and digest separately lets a
     * reset/rebind or a same-episode reference replacement between the two reads pair an OLD
     * position with a NEW digest -- provenance for a moment the new map never measured. Null when
     * there is no active mapping; null position when the playback time is not within matched
     * content, which the caller must treat as "no provenance this instant" rather than "provenance
     * without a position".
     */
    data class ActiveReference(
        val episodeUuid: String,
        val referenceVersion: String?,
        val matchedReferenceTimeMs: Long?,
    )

    /** The sorted anchor lists plus drift-filter state; writers hold the manager's lock. */
    internal val mapping = MappingAccumulator()

    @Volatile
    private var snapshotPlaybackToReference: List<TimeMappingEntry> = emptyList()

    /**
     * SHA-256 of the reference data the ACTIVE mapping was built from, or null when no mapping is
     * active (core cloud-assistant.md `reference_asset_version`). Computed ONCE when the reference
     * is bound, never re-hashed per read, and cleared with the rest of the state on reset and on the
     * cloud-only path -- a version without an active map would claim provenance the turn cannot
     * verify. Missing provenance is ordinary: callers omit it and the turn proceeds.
     */
    @Volatile
    private var activeReferenceVersion: String? = null

    @Volatile
    private var publishedReference = PublishedReference(emptyList(), null, null)

    @Volatile
    private var snapshotReferenceToPlayback: List<TimeMappingEntry> = emptyList()

    /** Episode the current mapping belongs to, or null when idle. Safe to read off the UI thread. */
    @Volatile
    var activeEpisodeUuid: String? = null
        private set

    /** Playback-time frontier of the tap's completed windows; NaN before any window completes. */
    @Volatile
    var tapFrontierSec = Double.NaN

    // Monotonic counter bumped on every snapshot publish, so consumers can react to mapping growth.
    private val _mappingVersion = MutableStateFlow(0L)
    val mappingVersion: StateFlow<Long> = _mappingVersion.asStateFlow()

    val mappingSnapshot: List<TimeMappingEntry> get() = snapshotPlaybackToReference

    /**
     * The same anchors ordered by REFERENCE time. Consumers that convert reference→playback --
     * which binary-search by reference time -- must read this list: the two orders agree only
     * while reference time strictly increases with playback time, and a small backward reference
     * step breaks that agreement.
     */
    val referenceMappingSnapshot: List<TimeMappingEntry> get() = snapshotReferenceToPlayback

    /** How many anchors the current mapping holds; the coverage figure a rebind reports. */
    val coverage: Int get() = snapshotPlaybackToReference.size

    /** Bind the mapping to an episode (prepare) or clear the binding (reset). */
    fun setActiveEpisode(episodeUuid: String?) {
        activeEpisodeUuid = episodeUuid
    }

    /** Bind the digest of the reference bytes the active map is built from, or clear it. */
    fun setActiveReferenceVersion(referenceVersion: String?) {
        activeReferenceVersion = referenceVersion
    }

    /**
     * Publish an immutable snapshot of the mapping lists for lock-free reads.
     */
    fun publish() {
        snapshotPlaybackToReference = mapping.playbackToReference.toList()
        // THE PROVENANCE TRAVELS WITH THE ENTRIES: one immutable object is the only thing readers of
        // activeReference consult, so episode/digest/position are bound by construction.
        publishedReference = PublishedReference(
            playbackToReference = snapshotPlaybackToReference,
            episodeUuid = activeEpisodeUuid,
            referenceVersion = activeReferenceVersion,
        )
        snapshotReferenceToPlayback = mapping.referenceToPlayback.toList()
        _mappingVersion.value++
    }

    fun activeReference(forPlaybackTimeMs: Int): ActiveReference? {
        val snapshot = publishedReference
        val uuid = snapshot.episodeUuid ?: return null
        // UNKNOWN PROVENANCE IS NOT NO MAPPING: a cloud-only turn can clear the digest while
        // processCloudMatches keeps publishing usable entries. The episode and matched position
        // survive with a null version; only the version is omitted downstream.
        return ActiveReference(
            episodeUuid = uuid,
            referenceVersion = snapshot.referenceVersion,
            matchedReferenceTimeMs = matchedReferenceTimeFrom(snapshot.playbackToReference, forPlaybackTimeMs)
                ?.times(1000)
                ?.toLong(),
        )
    }

    /** Reference time gated on matched content. Returns null during ads or unmapped regions. */
    fun matchedReferenceTime(forPlaybackTimeMs: Int): Double? = matchedReferenceTimeFrom(snapshotPlaybackToReference, forPlaybackTimeMs)

    @Volatile
    private var lastMatchedContentResult = true

    private fun matchedReferenceTimeFrom(entries: List<TimeMappingEntry>, forPlaybackTimeMs: Int): Double? {
        val playbackTimeSec = forPlaybackTimeMs / 1000.0
        if (!FingerprintTimingManager.isWithinMatchedContent(playbackTimeSec, entries, allowTrailingGrace = !isLiveEdgeUnmatched(entries))) {
            if (lastMatchedContentResult) {
                lastMatchedContentResult = false
                logMatchedContentTransition(playbackTimeSec, entries, matched = false)
            }
            return null
        }
        if (!lastMatchedContentResult) {
            lastMatchedContentResult = true
            logMatchedContentTransition(playbackTimeSec, entries, matched = true)
        }
        return FingerprintTimingManager.interpolate(
            time = playbackTimeSec,
            entries = entries,
            keySelector = { it.playbackTime },
            valueSelector = { it.referenceTime },
        )
    }

    private fun isLiveEdgeUnmatched(entries: List<TimeMappingEntry>): Boolean = FingerprintTimingManager.isLiveEdgeUnmatched(tapFrontierSec, entries.lastOrNull()?.playbackTime)

    private fun logMatchedContentTransition(playbackTime: Double, entries: List<TimeMappingEntry>, matched: Boolean) {
        // Binary search to find the bracketing entries for context
        var lo = 0
        var hi = entries.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (entries[mid].playbackTime <= playbackTime) lo = mid + 1 else hi = mid
        }
        val before = if (hi > 0) entries[hi - 1].playbackTime else null
        val after = if (hi < entries.size) entries[hi].playbackTime else null
        val gap = if (before != null && after != null) after - before else null
        Timber.d(
            "FingerprintTimingManager: highlight %s at %.1fs — before=%.1f after=%.1f gap=%.1f entries=%d",
            if (matched) "RESUMED" else "SUPPRESSED",
            playbackTime,
            before ?: -1.0,
            after ?: -1.0,
            gap ?: -1.0,
            entries.size,
        )
    }
}
