package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import androidx.media3.common.C
import au.com.shiftyjelly.pocketcasts.analytics.AnalyticsTracker
import au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.BuildConfig
import au.com.shiftyjelly.pocketcasts.repositories.di.FingerprintScope
import au.com.shiftyjelly.pocketcasts.repositories.di.TranscriptReferenceBaseUrl
import au.com.shiftyjelly.pocketcasts.repositories.playback.ExoPlayerDataSourceFactory
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.shouldCacheEntireEpisode
import au.com.shiftyjelly.pocketcasts.repositories.podcast.ChapterManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.GeneratedChaptersAvailability
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.Network
import au.com.shiftyjelly.pocketcasts.utils.Util
import au.com.shiftyjelly.pocketcasts.utils.featureflag.Feature
import au.com.shiftyjelly.pocketcasts.utils.featureflag.FeatureFlag
import au.com.shiftyjelly.pocketcasts.utils.fingerprint.FingerprintDecodePolicy
import au.com.shiftyjelly.pocketcasts.utils.fingerprint.FingerprintPolicy
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.GeneratedChaptersDownloadTriggerType
import com.automattic.eventhorizon.SyncedTranscriptsPreparationCompletedEvent
import com.automattic.eventhorizon.SyncedTranscriptsPreparationFailedEvent
import com.automattic.eventhorizon.SyncedTranscriptsPreparationStartedEvent
import com.automattic.eventhorizon.SyncedTranscriptsUnavailableEvent
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import uniffi.fingerprint_uniffi.CheckpointMatcher
import uniffi.fingerprint_uniffi.StreamingWindowedFingerprinter
import uniffi.fingerprint_uniffi.WindowedFingerprint

/**
 * Opens audio through MediaExtractor/MediaCodec, following the player's on-disk cache when one
 * applies. The caller's liveness predicate lets an open abandon itself when the episode it was
 * started for has been superseded.
 */
class MediaCodecAudioStreamOpener(
    private val dataSourceFactory: Lazy<ExoPlayerDataSourceFactory>,
) : AudioStreamOpener {

    override suspend fun open(
        audioFilePath: String,
        startingAt: Double,
        sharedCacheKey: String?,
        isCurrent: () -> Boolean,
        followPlayerCache: Boolean,
    ): FingerprintTimingManager.AudioStream {
        val isRemoteUrl = audioFilePath.startsWith("http://") || audioFilePath.startsWith("https://")
        if (!isRemoteUrl && !File(audioFilePath).exists()) {
            throw FingerprintTimingManager.AudioUnavailableException("audio file not found at $audioFilePath")
        }

        val factory = dataSourceFactory.get()
        // Only follow the player's on-disk cache when it actually exists; otherwise read the URL
        // through the app's HTTP stack so requests carry the player's headers and connection pool.
        val cacheKey = sharedCacheKey?.takeIf { isRemoteUrl && factory.isCacheAvailable }
        val isActive = isCurrent
        val extractor = MediaExtractor()
        val cacheSource = when {
            cacheKey != null && followPlayerCache -> StreamingMediaDataSource(
                dataSourceFactory = factory.blockingCacheFactory,
                uri = audioFilePath.toUri(),
                cacheKey = cacheKey,
                isActive = isActive,
                cachedLengthAt = { position, length -> factory.cachedLengthAt(cacheKey, position, length) },
            )

            // Bounded resolves target regions the player may not have cached yet; read through
            // the cache instead of waiting for the player to fill it.
            cacheKey != null -> StreamingMediaDataSource(
                dataSourceFactory = factory.cacheFactory,
                uri = audioFilePath.toUri(),
                cacheKey = cacheKey,
                isActive = isActive,
            )

            isRemoteUrl -> StreamingMediaDataSource(
                dataSourceFactory = factory.upstreamFactory,
                uri = audioFilePath.toUri(),
                isActive = isActive,
            )

            else -> null
        }
        try {
            if (cacheSource != null) {
                extractor.setDataSource(cacheSource)
            } else {
                extractor.setDataSource(audioFilePath)
            }
        } catch (e: CancellationException) {
            // Cancellation is not an open failure, don't let it reach markFailed.
            extractor.release()
            cacheSource?.close()
            throw e
        } catch (e: Exception) {
            extractor.release()
            cacheSource?.close()
            throw FingerprintTimingManager.AudioOpenException(e)
        }

        val audioTrackIndex = (0 until extractor.trackCount).firstOrNull { i ->
            extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        if (audioTrackIndex == null) {
            extractor.release()
            cacheSource?.close()
            throw FingerprintTimingManager.AudioUnavailableException("no audio track found")
        }

        try {
            extractor.selectTrack(audioTrackIndex)
            val format = extractor.getTrackFormat(audioTrackIndex)
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/mpeg"

            var startSec = startingAt
            if (startingAt > 0) {
                extractor.seekTo((startingAt * 1_000_000).toLong(), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val landedUs = extractor.sampleTime
                if (landedUs >= 0) {
                    startSec = landedUs / 1_000_000.0
                }
                Timber.d(
                    "FingerprintTimingManager: extractor seek requested=%.2fs landed=%.2fs",
                    startingAt,
                    startSec,
                )
            }

            val codec = MediaCodec.createDecoderByType(mime)
            return FingerprintTimingManager.AudioStream(extractor, codec, format, sampleRate, channelCount, startSec, cacheSource)
        } catch (e: CancellationException) {
            // Cancellation is not an open failure, don't let it reach markFailed.
            extractor.release()
            cacheSource?.close()
            throw e
        } catch (e: Exception) {
            extractor.release()
            cacheSource?.close()
            throw FingerprintTimingManager.AudioOpenException(e)
        }
    }
}

/**
 * Opens one audio stream for decoding, positioned at [startingAt] seconds. Throws
 * [FingerprintTimingManager.AudioUnavailableException] when the audio cannot be read at all, and
 * [FingerprintTimingManager.AudioOpenException] when opening it fails.
 */
interface AudioStreamOpener {
    /**
     * [sharedCacheKey] follows the player's on-disk cache when one applies; [isCurrent] lets an open
     * abandon itself once the episode it was started for has been superseded.
     */
    suspend fun open(
        audioFilePath: String,
        startingAt: Double,
        sharedCacheKey: String?,
        isCurrent: () -> Boolean,
        followPlayerCache: Boolean = true,
    ): FingerprintTimingManager.AudioStream
}

/** Builds a checkpoint matcher holding a reference's checkpoints, or null when it has none. */
fun interface CheckpointMatcherFactory {
    fun create(reference: ReferenceFingerprint): CheckpointMatcher?
}

/** The inherited library's matcher. Needs the native library, so it is injected, not constructed inline. */
class NativeCheckpointMatcherFactory : CheckpointMatcherFactory {
    override fun create(reference: ReferenceFingerprint): CheckpointMatcher? {
        val checkpoints = reference.libraryCheckpoints()
        if (checkpoints.isEmpty()) return null
        val matcher = CheckpointMatcher()
        for (checkpoint in checkpoints) {
            matcher.add(
                checkpoint.timestampSeconds,
                checkpoint.hashes.map { it.toUInt() },
                reference.checkpointDurationSeconds,
            )
        }
        return matcher
    }
}

/** Builds the windowed fingerprinter for a stream's sample rate and channel count. */
fun interface WindowedFingerprinterFactory {
    fun create(sampleRate: Int, channelCount: Int): StreamingWindowedFingerprinter
}

/** The inherited library's fingerprinter. Needs the native library, so it is injected, not constructed inline. */
class NativeWindowedFingerprinterFactory : WindowedFingerprinterFactory {
    override fun create(sampleRate: Int, channelCount: Int): StreamingWindowedFingerprinter = StreamingWindowedFingerprinter(
        sampleRate.toUInt(),
        channelCount.toUShort(),
        FingerprintConstants.WINDOW_DURATION_MS.toUInt(),
        FingerprintConstants.WINDOW_INTERVAL_MS.toUInt(),
    )
}

@Singleton
class FingerprintTimingManager @Inject constructor(
    private val playbackManager: PlaybackManager,
    private val referenceRetriever: FingerprintReferenceRetriever,
    private val eventHorizon: EventHorizon,
    @ApplicationContext private val context: Context,
    private val chapterManager: Lazy<ChapterManager>,
    private val settings: Settings,
    private val dataSourceFactory: Lazy<ExoPlayerDataSourceFactory>,
    private val pcmTap: FingerprintPcmTap,
    private val cloudConfig: CloudConfig,
    private val cloudFetcher: CloudReferenceSource,
    private val cloudReferenceStore: CloudReferenceStore,
    private val decodePolicy: FingerprintDecodePolicy,
    private val generatedChaptersAvailability: GeneratedChaptersAvailability,
    /**
     * Where preparation and decoding run. Injected so a caller can own the lifetime of that work;
     * production gets its own supervisor scope on [Dispatchers.Default].
     */
    @FingerprintScope private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Opens the audio to decode. Injected so decoding can be driven without a media stack. */
    private val audioStreamOpener: AudioStreamOpener = MediaCodecAudioStreamOpener(dataSourceFactory),
    /** Builds the windowed fingerprinter for one stream. Injected because it needs the native library. */
    private val fingerprinterFactory: WindowedFingerprinterFactory = NativeWindowedFingerprinterFactory(),
    /** Builds a checkpoint matcher from a decoded reference. Also needs the native library. */
    private val matcherFactory: CheckpointMatcherFactory = NativeCheckpointMatcherFactory(),
    /** Where transcript references are served. Injected so a caller can point it at its own host. */
    @TranscriptReferenceBaseUrl private val transcriptBaseUrl: String = "${BuildConfig.SERVER_SHOW_NOTES_URLS}/generated_transcripts/",
) {

    /** Who asked for preparation; decides whether streaming over a metered network is acceptable. */
    enum class PrepareTrigger {
        PLAYBACK,
        TRANSCRIPT_VIEW,
        BOOKMARK,
        CHAT,
        ;

        val downloadTrigger: GeneratedChaptersDownloadTriggerType
            get() = when (this) {
                PLAYBACK -> GeneratedChaptersDownloadTriggerType.Playback
                TRANSCRIPT_VIEW -> GeneratedChaptersDownloadTriggerType.TranscriptView
                BOOKMARK -> GeneratedChaptersDownloadTriggerType.Bookmark
                CHAT -> GeneratedChaptersDownloadTriggerType.Chat
            }
    }

    /**
     * One usable Auris reference: the bytes to match against, and the identity of those bytes so a
     * saved mapping can record which reference produced its entries.
     */
    internal data class ResolvedCloudReference(
        val payload: ByteArray,
        val format: String?,
        val payloadHash: String,
    )

    internal suspend fun resolveCloudMatcher(
        cloudBaseUrl: String,
        episodeUuid: String,
        podcastUuid: String,
    ): CheckpointMatcher? = resolveCloudReference(cloudBaseUrl, episodeUuid, podcastUuid)
        ?.let { cloudFetcher.buildMatcher(it.payload) }

    /**
     * The same resolution, stopping at the payload. Building the matcher needs the native library,
     * so which reference survives a revalidation is decided — and observable — one step earlier.
     */
    internal suspend fun resolveCloudReferencePayload(
        cloudBaseUrl: String,
        episodeUuid: String,
        podcastUuid: String,
    ): ByteArray? = resolveCloudReference(cloudBaseUrl, episodeUuid, podcastUuid)?.payload

    /**
     * Resolves the cloud reference for one preparation (delta: fingerprint revalidation).
     *
     * - Fresh 200: decode, persist payload + new etag, use it.
     * - 304 against the stored etag: keep and decode the stored payload.
     * - Unavailable (offline, timeout, 503, a 401 that persists after the refresh): decode the
     *   stored payload anyway — a failed revalidation must never drop alignment that a stored
     *   reference still supports; only a 200 replaces it.
     * - A 304 whose stored payload is missing or unusable: one unconditional refetch so a fresh
     *   200 can replace the stale entry. Unavailable does NOT refetch -- offline, a 404 or a
     *   persistent 401 stays a single request, not a second full attempt.
     */
    internal suspend fun resolveCloudReference(
        cloudBaseUrl: String,
        episodeUuid: String,
        podcastUuid: String,
    ): ResolvedCloudReference? {
        val stored = cloudReferenceStore.load(episodeUuid)
        when (val fetched = cloudFetcher.fetchReference(cloudBaseUrl, episodeUuid, podcastUuid, stored?.etag)) {
            is CloudFingerprintReferenceFetcher.Fetch.Fresh -> {
                cloudReferenceStore.save(episodeUuid, fetched.payload, fetched.etag)
                Timber.d("FingerprintTimingManager: cloud reference loaded (${fetched.payload.size} bytes) for $episodeUuid")
                fingerprintSource(episodeUuid, source = "cloud", reason = "fetch", status = "ok")
                return resolved(fetched.payload)
            }

            is CloudFingerprintReferenceFetcher.Fetch.NotModified -> {
                if (stored != null && ReferenceFingerprint.decode(stored.payload, ReferenceFingerprint.AURIS_FORMAT)?.libraryCheckpoints()?.isNotEmpty() == true) {
                    Timber.d("FingerprintTimingManager: cloud reference revalidated (304) for $episodeUuid")
                    fingerprintSource(episodeUuid, source = "cloud", reason = "revalidated", status = "ok")
                    return resolved(stored.payload)
                }
                // 304 but the stored payload is missing or corrupt: one unconditional refetch.
                val refetched = cloudFetcher.fetchReference(cloudBaseUrl, episodeUuid, podcastUuid, null)
                if (refetched is CloudFingerprintReferenceFetcher.Fetch.Fresh) {
                    cloudReferenceStore.save(episodeUuid, refetched.payload, refetched.etag)
                    Timber.d("FingerprintTimingManager: cloud reference refetched (${refetched.payload.size} bytes) for $episodeUuid")
                    fingerprintSource(episodeUuid, source = "cloud", reason = "refetch", status = "ok")
                    return resolved(refetched.payload)
                }
                fingerprintSource(
                    episodeUuid,
                    source = "fallback",
                    reason = "refetch-" + ((refetched as? CloudFingerprintReferenceFetcher.Fetch.Unavailable)?.reason ?: "no-reference"),
                    status = "no-reference",
                )
            }

            is CloudFingerprintReferenceFetcher.Fetch.Unavailable -> {
                if (stored != null && ReferenceFingerprint.decode(stored.payload, ReferenceFingerprint.AURIS_FORMAT)?.libraryCheckpoints()?.isNotEmpty() == true) {
                    Timber.d("FingerprintTimingManager: revalidation failed; keeping stored cloud reference for $episodeUuid")
                    fingerprintSource(episodeUuid, source = "cloud", reason = fetched.reason, status = "kept-stored")
                    return resolved(stored.payload)
                }
                // No refetch here: with nothing stored, offline / 404 / persistent 401 ends now.
                fingerprintSource(episodeUuid, source = "fallback", reason = fetched.reason, status = "no-reference")
            }
        }
        Timber.d("FingerprintTimingManager: cloud reference unavailable for $episodeUuid")
        return null
    }

    /**
     * THE one decision line per resolve: which reference source the episode used, and why.
     * The fetcher reports its reason through [CloudFingerprintReferenceFetcher.Fetch.Unavailable]
     * instead of logging its own decision, so a resolve can never log two contradicting lines.
     * Carries the episode id (the same non-secret id the Timber.d lines above name) and never a
     * token or a URL.
     */
    private fun fingerprintSource(episodeUuid: String, source: String, reason: String, status: String) {
        Timber.i("fingerprint source=%s reason=%s status=%s episode=%s", source, reason, status, episodeUuid)
    }

    private fun resolved(payload: ByteArray): ResolvedCloudReference = ResolvedCloudReference(
        payload = payload,
        format = ReferenceFingerprint.decode(payload, ReferenceFingerprint.AURIS_FORMAT)?.format,
        payloadHash = ReferenceFingerprint.sha256(payload),
    )

    sealed interface State {
        data object Idle : State
        data object Preparing : State
        data class Active(val coverage: Int) : State
        data class Failed(val error: Throwable, val episodeUuid: String?) : State
        data class Unavailable(val episodeUuid: String?) : State
    }

    data class TimeMappingEntry(
        val playbackTime: Double,
        val referenceTime: Double,
        val score: Float = 0f,
    )

    data class DebugRejection(
        val playbackTime: Double,
        val score: Float?,
    )

    internal data class SearchWindow(
        val startSec: Double,
        val endSec: Double,
    )

    private val _stateFlow = MutableStateFlow<State>(State.Idle)
    val stateFlow: StateFlow<State> = _stateFlow.asStateFlow()
    val state: State get() = _stateFlow.value
    val mappingSnapshot: List<TimeMappingEntry> get() = snapshotPlaybackToReference

    /**
     * The same anchors ordered by REFERENCE time. Consumers that convert reference→playback --
     * which binary-search by reference time -- must read this list: the two orders agree only
     * while reference time strictly increases with playback time, and a small backward reference
     * step breaks that agreement.
     */
    val referenceMappingSnapshot: List<TimeMappingEntry> get() = snapshotReferenceToPlayback

    // Monotonic counter bumped on every snapshot publish, so consumers can react to mapping growth.
    private val _mappingVersion = MutableStateFlow(0L)
    val mappingVersion: StateFlow<Long> = _mappingVersion.asStateFlow()

    /** Episode the current mapping belongs to, or null when idle. Safe to read off the UI thread. */
    @Volatile
    var activeEpisodeUuid: String? = null
        private set

    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val mutex = Mutex()
    private val activeResolves = AtomicInteger(0)

    // Mapping state: writers mutate the accumulator under mutex, then atomically publish via @Volatile.
    // Readers access the snapshot without locking, safe for use from the UI thread.
    private val mapping = MappingAccumulator()

    @Volatile
    private var snapshotPlaybackToReference: List<TimeMappingEntry> = emptyList()

    /**
     * The immutable publication backing [activeReference]: the mapping entries are published
     * TOGETHER with the episode and digest they belong to, so a reader can never combine one map's
     * position with another map's provenance. A reset/rebind replaces this object wholesale.
     */
    private data class PublishedReference(
        val playbackToReference: List<TimeMappingEntry>,
        val episodeUuid: String?,
        val referenceVersion: String?,
    )

    @Volatile
    private var publishedReference = PublishedReference(emptyList(), null, null)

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
    private var snapshotReferenceToPlayback: List<TimeMappingEntry> = emptyList()

    // Debug rejections: accumulated across seek-restarts, cleared on stop() or episode change.
    private var debugRejections = mutableListOf<DebugRejection>()

    @Volatile
    var debugRejectionsSnapshot: List<DebugRejection> = emptyList()
        private set

    private var generationJob: Job? = null
    private var downloadObserverJob: Job? = null

    // Playback time of the newest window the tap has completed (matched or not) in the current
    // stream; NaN until the first window. Lets the grace gates tell "pending" from "unmatched".
    @Volatile
    private var tapFrontierSec = Double.NaN

    @Volatile
    private var catchUpJob: Job? = null

    @Volatile
    private var generation = 0L

    @VisibleForTesting
    internal var debugTrackingEnabled = false

    // Context for current preparation
    private var currentTrigger = PrepareTrigger.PLAYBACK
    private var retainedTrigger: PrepareTrigger? = null

    @Volatile
    private var currentEpisodeUuid: String? = null
    private var preparingEpisodeUuid: String? = null
    private var currentAudioFilePath: String? = null
    private var currentSharedCacheKey: String? = null
    private var currentDurationSec: Double = 0.0
    private var currentReferenceData: ByteArray? = null
    private var currentReferenceFilePath: String? = null
    private var currentReference: ReferenceFingerprint? = null
    private var currentMatcher: CheckpointMatcher? = null

    // Cloud-alignment path: reference data served by the Auris cloud
    // (/api/v1/episodes/{id}/fingerprints), scored by the same inherited library's matcher as the
    // transcript path above. The two references are independent; the fingerprinter is shared.
    private var cloudMatcher: CheckpointMatcher? = null
    private var cloudReferenceInUse: ResolvedCloudReference? = null
    private var cloudFirstMappingLogged = false
    private var hasReachedActive = false
    private var hasTrackedFailure = false

    // Analytics context for the current preparation.
    private var preparationStartMs: Long = 0

    @Volatile
    private var currentIsStreaming: Boolean = false

    // When true, decode the whole file locally from the start instead of following the PCM tap,
    // so the full reference<->playback map is available for chapter alignment.
    @Volatile
    private var currentEager: Boolean = false

    init {
        observePlaybackForProactivePreparation()
    }

    private fun observePlaybackForProactivePreparation() {
        scope.launch {
            var lastEpisodeUuid: String? = null
            playbackManager.playbackStateFlow.collect { state ->
                // NOT gated on Feature.SYNCED_TRANSCRIPTS (upstream's transcript screen): the
                // cloud assistant answers about "this moment" from this fingerprint, and its
                // trigger is playback start. The flag defaults off outside debug builds, so gating
                // here silently stopped episode registration in release builds.
                // Chapters no longer take part: registration is ours now, for every listener and
                // every episode, so only start and stop move it. A chapters change needs nothing.
                val uuid = state.episodeUuid
                if (state.isPlaying && !uuid.isNullOrEmpty() && uuid != lastEpisodeUuid) {
                    lastEpisodeUuid = uuid
                    updatePlaybackPreparation(uuid)
                } else if (lastEpisodeUuid != null && (state.isEmpty || state.isStopped)) {
                    lastEpisodeUuid = null
                    stop()
                }
            }
        }
    }

    private suspend fun updatePlaybackPreparation(episodeUuid: String) {
        // OUR TRIGGER, NOT UPSTREAM'S. Playback start registers the episode for the cloud
        // assistant for every listener and every episode: the assistant answers "where am I" from
        // this fingerprint, and nothing in the specs limits that to Plus subscribers or to episodes
        // with generated chapters. Upstream's chapters/subscription gate still decides its own
        // transcript preparation below; the metered-network guard is the one that applies here too.
        if (!isPlaybackRegistrationBlocked()) {
            prepareCurrentEpisode(PrepareTrigger.PLAYBACK)
        } else {
            releasePlaybackPreparation(episodeUuid)
        }
    }

    /**
     * The only thing that stops playback-start registration: a metered network the listener asked
     * to be warned about. Deliberately ignores upstream's `isGeneratedChaptersAllowed` and
     * `hasGeneratedChapters`, which scope upstream's generated-chapters feature, not ours.
     */
    private fun isPlaybackRegistrationBlocked(): Boolean = shouldBlockOnDemandResolve(
        isDownloaded = false,
        warnOnMeteredNetwork = settings.warnOnMeteredNetwork.value,
        isUnmetered = { Network.isUnmeteredConnection(context) },
    )

    private suspend fun releasePlaybackPreparation(episodeUuid: String) {
        Timber.d("FingerprintTimingManager: skipping playback preparation for $episodeUuid")
        mutex.withLock {
            val ownerEpisodeUuid = currentEpisodeUuid ?: preparingEpisodeUuid
            val isOtherEpisode = ownerEpisodeUuid != null && ownerEpisodeUuid != episodeUuid
            val isPlaybackOnly = ownerEpisodeUuid == episodeUuid && currentTrigger == PrepareTrigger.PLAYBACK
            if (isOtherEpisode || isPlaybackOnly) {
                resetToIdle()
            }
        }
    }

    fun prepareForCurrentEpisode(trigger: PrepareTrigger) {
        scope.launch { prepareCurrentEpisode(trigger) }
    }

    private suspend fun prepareCurrentEpisode(trigger: PrepareTrigger, retained: PrepareTrigger? = null) {
        val episode = playbackManager.getCurrentEpisode() ?: run {
            // No episode is currently loaded, so there is no episode UUID to attribute this to.
            markUnavailable(reason = "no_episode", episodeUuid = null)
            return
        }

        val episodeUuid = episode.uuid
        val podcastUuid = episode.podcastOrSubstituteUuid
        // Fingerprint the progressive enclosure, not the HLS rendition; timings may drift if the renditions differ.
        val audioSource = episode.downloadedFilePath ?: episode.downloadUrl
        // Reuse the player's on-disk cache (same UUID key) instead of a second download when it applies.
        val sharedCacheKey = episodeUuid.takeIf {
            shouldCacheEntireEpisode(
                episode = episode,
                isHlsStream = episode.isStreamUrlHls,
                cacheEntirePlayingEpisodeEnabled = settings.cacheEntirePlayingEpisode.value,
                maxCacheSizeBytes = settings.getExoPlayerCacheEntirePlayingEpisodeSizeInMB() * 1024 * 1024L,
            )
        }

        val gen: Long
        mutex.withLock {
            // Already prepared for this episode — reuse existing state. A failed preparation may
            // retry when the user opens the transcript or a chat quote, since the failure could be transient.
            val retryableFailure = canRetryFailedPreparation(trigger) && state is State.Failed
            if (currentEpisodeUuid == episodeUuid && state !is State.Idle && !retryableFailure) {
                if (trigger != PrepareTrigger.PLAYBACK) {
                    currentTrigger = trigger
                }
                retainTrigger(trigger)
                return
            }
            // The tap builds the map progressively; keep whatever the last episode accumulated.
            persistMappingCacheIfFull()
            resetState()
            generation++
            gen = generation
            preparingEpisodeUuid = episodeUuid
            currentTrigger = trigger
            retainTrigger(trigger)
            retained?.let(::retainTrigger)
        }
        scope.launch {
            // Abort if a newer stop()/prepare() has started since we acquired the lock.
            if (gen != generation) return@launch
            startDownloadCompletionObserver(episodeUuid)
            prepareForEpisode(gen, episodeUuid, podcastUuid, audioSource, sharedCacheKey, episode.isDownloaded, episode.duration, trigger)
        }
    }

    private fun startDownloadCompletionObserver(episodeUuid: String) {
        downloadObserverJob?.cancel()
        downloadObserverJob = scope.launch {
            playbackManager.playbackStateFlow.collect { state ->
                if (state.episodeUuid == episodeUuid && state.isPlaying) {
                    maybeAdoptDownloadedCopy(episodeUuid)
                }
            }
        }
    }

    /** A finished download supersedes streaming: local decode is cheaper and unlocks the eager pass. */
    private fun maybeAdoptDownloadedCopy(episodeUuid: String) {
        if (!currentIsStreaming) return
        val episode = playbackManager.getCurrentEpisode() ?: return
        if (episode.uuid != episodeUuid || !episode.isDownloaded) return
        scope.launch {
            val trigger: PrepareTrigger
            val retained: PrepareTrigger?
            mutex.withLock {
                if (currentEpisodeUuid != episodeUuid || !currentIsStreaming) return@launch
                trigger = currentTrigger
                retained = retainedTrigger
                generation++
                resetState()
                _stateFlow.value = State.Idle
            }
            Timber.d("FingerprintTimingManager: episode finished downloading — switching to local file")
            prepareCurrentEpisode(trigger, retained)
        }
    }

    fun stop() {
        scope.launch {
            mutex.withLock {
                resetToIdle()
            }
        }
        Timber.d("FingerprintTimingManager: stopped")
    }

    private fun resetToIdle() {
        generation++
        persistMappingCacheIfFull()
        resetState()
        _stateFlow.value = State.Idle
    }

    fun onTranscriptShown(episodeUuid: String) {
        if (playbackManager.getCurrentEpisode()?.uuid != episodeUuid) return
        prepareForCurrentEpisode(PrepareTrigger.TRANSCRIPT_VIEW)
    }

    fun onChatQuoteShown(episodeUuid: String) {
        if (playbackManager.getCurrentEpisode()?.uuid != episodeUuid) return
        prepareForCurrentEpisode(PrepareTrigger.CHAT)
    }

    fun onTranscriptDismissed(episodeUuid: String) {
        scope.launch {
            mutex.withLock {
                val ownerEpisodeUuid = currentEpisodeUuid ?: preparingEpisodeUuid
                if (ownerEpisodeUuid == episodeUuid && currentTrigger == PrepareTrigger.TRANSCRIPT_VIEW) {
                    currentTrigger = retainedTrigger ?: PrepareTrigger.PLAYBACK
                    if (retainedTrigger == null && isPlaybackRegistrationBlocked()) {
                        resetToIdle()
                    }
                }
            }
        }
    }

    /**
     * Playback time for [referenceTime] when the active mapping is dense around it, so a full
     * on-demand resolve is unnecessary. Null when the mapping is missing, sparse, or another
     * episode's. Allows the same trailing grace past the last anchor as [isWithinMatchedContent],
     * since the tap-built map lags the playhead by a window length.
     */
    fun densePlaybackTime(episodeUuid: String, referenceTime: Duration): Duration? {
        if (activeEpisodeUuid != episodeUuid) return null
        val playback = densePlaybackSec(
            referenceTimeSec = referenceTime.toDouble(DurationUnit.SECONDS),
            entries = snapshotReferenceToPlayback,
            allowTrailingGrace = !isLiveEdgeUnmatched(snapshotPlaybackToReference),
        ) ?: return null
        return playback.seconds
    }

    /** True when completed tap windows have passed the newest anchor without matching, so the live edge is an ad. */
    private fun isLiveEdgeUnmatched(entries: List<TimeMappingEntry>): Boolean = isLiveEdgeUnmatched(tapFrontierSec, entries.lastOrNull()?.playbackTime)

    /**
     * One-shot bounded resolve of a generated chapter's reference time to the playback timeline.
     * Decodes only a small search window around the expected location, matches into a scratch
     * accumulator, and never touches the continuous mapping or the public state.
     */
    suspend fun resolvePlaybackTime(
        episode: BaseEpisode,
        referenceTime: Duration,
        trigger: GeneratedChaptersDownloadTriggerType,
    ): ChapterSeekResult {
        if (decodePolicy.current() != FingerprintPolicy.PLATFORM) {
            return densePlaybackTime(episode.uuid, referenceTime)
                ?.let { ChapterSeekResult.Resolved(it, usedPrior = true) }
                ?: ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_UNSUPPORTED_DEVICE)
        }
        val audioSource = episode.downloadedFilePath
            ?: episode.downloadUrl
            ?: return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_NO_AUDIO_SOURCE)
        // Resolves block on codec dequeues and network reads, so keep them off the Default pool.
        return withContext(Dispatchers.IO) {
            performResolve(
                episodeUuid = episode.uuid,
                podcastUuid = episode.podcastOrSubstituteUuid,
                audioSource = audioSource,
                isDownloaded = episode.isDownloaded,
                referenceTimeSec = referenceTime.toDouble(DurationUnit.SECONDS),
                trigger = trigger,
            )
        }
    }

    private suspend fun performResolve(
        episodeUuid: String,
        podcastUuid: String,
        audioSource: String,
        isDownloaded: Boolean,
        referenceTimeSec: Double,
        trigger: GeneratedChaptersDownloadTriggerType,
    ): ChapterSeekResult {
        val blocked = shouldBlockOnDemandResolve(
            isDownloaded = isDownloaded,
            warnOnMeteredNetwork = settings.warnOnMeteredNetwork.value,
            isUnmetered = { Network.isUnmeteredConnection(context) },
        )
        if (blocked) {
            Timber.d("FingerprintTimingManager: skipping on-demand resolve on metered network")
            return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_METERED_NETWORK)
        }
        var estimatedPlayback: Double? = null
        var warmReference: ReferenceFingerprint? = null
        var sharedCacheKey: String? = null
        mutex.withLock {
            if (currentEpisodeUuid == episodeUuid) {
                warmReference = currentReference
                sharedCacheKey = currentSharedCacheKey
                estimatedPlayback = interpolate(
                    time = referenceTimeSec,
                    entries = snapshotReferenceToPlayback,
                    keySelector = { it.referenceTime },
                    valueSelector = { it.playbackTime },
                )
            }
        }
        val usedPrior = estimatedPlayback != null

        // The fetch and the decode get separate budgets, so a slow reference download can't eat the decode time.
        // Only a definitive 404 reports the reference as missing; transient fetch failures stay retryable.
        val reference = warmReference ?: run {
            val fetched = withTimeoutOrNull(FingerprintConstants.ON_DEMAND_FETCH_TIMEOUT_MS) {
                loadOrFetchReferenceData(podcastUuid, episodeUuid, audioSource, isDownloaded, trigger)
            } ?: return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_TIMEOUT)
            val referenceData = when (fetched) {
                is FingerprintReferenceRetriever.FetchResult.Success -> fetched.data

                is FingerprintReferenceRetriever.FetchResult.NotFound ->
                    return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_NO_REFERENCE)

                is FingerprintReferenceRetriever.FetchResult.Error ->
                    return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_REFERENCE_FETCH_FAILED)
            }
            ReferenceFingerprint.decode(referenceData, ReferenceFingerprint.TRANSCRIPT_FORMAT)
                ?: return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_NO_REFERENCE)
        }
        val matcher = buildMatcher(reference)
            ?: return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_NO_REFERENCE)

        val window = searchWindow(referenceTimeSec, estimatedPlayback)
        val acc = MappingAccumulator()
        activeResolves.incrementAndGet()
        val timedOut = try {
            matcher.use {
                withTimeoutOrNull(FingerprintConstants.ON_DEMAND_DECODE_TIMEOUT_MS) {
                    streamFingerprintBounded(
                        audioFilePath = audioSource,
                        matcher = it,
                        startingAt = alignToWindowGrid(window.startSec),
                        endingAt = window.endSec,
                        targetReferenceSec = referenceTimeSec,
                        acc = acc,
                        cacheKey = sharedCacheKey,
                    )
                } == null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "FingerprintTimingManager: on-demand resolve failed for $episodeUuid")
            return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_AUDIO_UNAVAILABLE)
        } finally {
            activeResolves.decrementAndGet()
        }

        // A timed-out decode may still have committed usable anchors; interpolate from what we have.
        if (acc.playbackToReference.size < FingerprintConstants.ON_DEMAND_MIN_ANCHORS) {
            return ChapterSeekResult.Unresolved(
                if (timedOut) ChapterSeekResult.REASON_TIMEOUT else ChapterSeekResult.REASON_NO_MATCH,
            )
        }
        val playback = interpolate(
            time = referenceTimeSec,
            entries = acc.referenceToPlayback,
            keySelector = { it.referenceTime },
            valueSelector = { it.playbackTime },
        ) ?: return ChapterSeekResult.Unresolved(ChapterSeekResult.REASON_NO_MATCH)

        mergeResolvedAnchors(episodeUuid, acc.playbackToReference)

        Timber.d(
            "FingerprintTimingManager: resolve ref=%.1f window=[%.1f,%.1f] anchors=%d playback=%.1f usedPrior=%b",
            referenceTimeSec,
            window.startSec,
            window.endSec,
            acc.referenceToPlayback.size,
            playback,
            usedPrior,
        )

        // The offset can be negative when the reference audio carries ads this copy doesn't,
        // so the resolved position must not be clamped to the reference time.
        return ChapterSeekResult.Resolved(
            playbackTime = max(0.0, playback).seconds,
            usedPrior = usedPrior,
        )
    }

    /** Resolved anchors passed the same drift filter, so folding them in only densifies the map. */
    private suspend fun mergeResolvedAnchors(episodeUuid: String, anchors: List<TimeMappingEntry>) {
        val tolerance = FingerprintConstants.WINDOW_INTERVAL_MS / 2000.0
        mutex.withLock {
            if (currentEpisodeUuid != episodeUuid) return
            var inserted = 0
            for (anchor in anchors) {
                if (!mapping.hasAnchorNear(anchor.playbackTime, tolerance)) {
                    mapping.insert(anchor)
                    inserted++
                }
            }
            if (inserted > 0) {
                publishSnapshot()
                val coverage = mapping.playbackToReference.size
                if (coverage >= FingerprintConstants.MINIMUM_COVERAGE_FOR_ACTIVE) {
                    markActive(coverage)
                }
                Timber.d("FingerprintTimingManager: merged $inserted resolved anchors into the mapping")
            }
        }
    }

    private suspend fun loadOrFetchReferenceData(
        podcastUuid: String,
        episodeUuid: String,
        audioSource: String,
        isDownloaded: Boolean,
        trigger: GeneratedChaptersDownloadTriggerType,
    ): FingerprintReferenceRetriever.FetchResult {
        if (isDownloaded) {
            referenceRetriever.loadReferenceData(audioSource)?.let { return FingerprintReferenceRetriever.FetchResult.Success(it) }
            referenceRetriever.loadCachedReference(episodeUuid)?.let {
                referenceRetriever.saveReferenceData(it, audioSource)
                return FingerprintReferenceRetriever.FetchResult.Success(it)
            }
        } else {
            referenceRetriever.loadCachedReference(episodeUuid)?.let { return FingerprintReferenceRetriever.FetchResult.Success(it) }
        }
        val baseUrl = transcriptBaseUrl
        val fetched = referenceRetriever.fetchReferenceData(baseUrl, podcastUuid, episodeUuid, trigger)
        if (fetched is FingerprintReferenceRetriever.FetchResult.Success) {
            if (isDownloaded) {
                referenceRetriever.saveReferenceData(fetched.data, audioSource)
            } else {
                referenceRetriever.saveCachedReference(episodeUuid, fetched.data)
            }
        }
        return fetched
    }

    private fun buildMatcher(reference: ReferenceFingerprint): CheckpointMatcher? = matcherFactory.create(reference)

    private suspend fun streamFingerprintBounded(
        audioFilePath: String,
        matcher: CheckpointMatcher,
        startingAt: Double,
        endingAt: Double,
        targetReferenceSec: Double,
        acc: MappingAccumulator,
        cacheKey: String?,
        followPlayerCache: Boolean = false,
    ) {
        // Capture the current generation so the decode aborts if the episode changes mid-resolve.
        val gen = generation
        val callerJob = currentCoroutineContext().job
        val isRemoteUrl = audioFilePath.startsWith("http://") || audioFilePath.startsWith("https://")
        audioStreamOpener.open(audioFilePath, startingAt, cacheKey, { gen == generation && callerJob.isActive }, followPlayerCache = followPlayerCache).use { stream ->
            stream.start()

            val streamer = fingerprinterFactory.create(stream.sampleRate, stream.channelCount)
            try {
                decodeAndFingerprint(
                    stream = stream,
                    gen = gen,
                    streamer = streamer,
                    startOffset = stream.startSec,
                    endingAt = endingAt,
                    stopWhen = { isResolveTargetCovered(acc, targetReferenceSec) },
                ) { windows ->
                    matchWindows(windows, matcher, stream.startSec, acc)
                }
                val tail = streamer.flush()
                if (tail.isNotEmpty()) {
                    matchWindows(tail, matcher, stream.startSec, acc)
                }
            } finally {
                streamer.close()
            }
        }
    }

    private fun elapsedPreparationMs(): Long = if (preparationStartMs == 0L) 0L else SystemClock.elapsedRealtime() - preparationStartMs

    private fun markUnavailable(
        reason: String,
        isStreaming: Boolean? = null,
        episodeUuid: String? = currentEpisodeUuid,
    ) {
        _stateFlow.value = State.Unavailable(episodeUuid)
        eventHorizon.track(
            SyncedTranscriptsUnavailableEvent(
                reason = reason,
                isStreaming = isStreaming,
                episodeUuid = episodeUuid ?: AnalyticsTracker.INVALID_OR_NULL_VALUE,
            ),
        )
    }

    private fun markFailed(error: Throwable, stage: String) {
        _stateFlow.value = State.Failed(error, currentEpisodeUuid)
        if (hasTrackedFailure) return
        hasTrackedFailure = true
        eventHorizon.track(
            SyncedTranscriptsPreparationFailedEvent(
                errorCode = 0,
                errorDomain = error.javaClass.name,
                stage = stage,
                durationMs = elapsedPreparationMs(),
                episodeUuid = currentEpisodeUuid ?: AnalyticsTracker.INVALID_OR_NULL_VALUE,
            ),
        )
    }

    private fun markActive(coverage: Int) {
        _stateFlow.value = State.Active(coverage)
        if (!hasReachedActive) {
            hasReachedActive = true
            Timber.d("FingerprintTimingManager: reached active state with $coverage mappings")
            eventHorizon.track(
                SyncedTranscriptsPreparationCompletedEvent(
                    durationMs = elapsedPreparationMs(),
                    isStreaming = currentIsStreaming,
                    episodeUuid = currentEpisodeUuid ?: AnalyticsTracker.INVALID_OR_NULL_VALUE,
                ),
            )
        }
    }

    fun referenceTime(forPlaybackTimeMs: Int): Double? {
        val playbackTimeSec = forPlaybackTimeMs / 1000.0
        return interpolate(
            time = playbackTimeSec,
            entries = snapshotPlaybackToReference,
            keySelector = { it.playbackTime },
            valueSelector = { it.referenceTime },
        )
    }

    fun playbackTimeMs(forReferenceTime: Double): Int? = playbackTimeMs(forReferenceTime, snapshotReferenceToPlayback)

    /**
     * Uncovered-tolerant conversion for a position that may not be covered, over ONE snapshot: the
     * covered read when the target is bracketed, otherwise its own reference time plus the offset
     * the map has already observed at the nearest covered point before it. See the companion
     * function for why dropping that offset would slide everything after an ad earlier by the ad's
     * length. Null only when there is no map at all.
     */
    fun estimatedPlaybackTimeMs(forReferenceTime: Double, entries: List<TimeMappingEntry>): Int? = estimateUncovered(forReferenceTime, entries)

    @Volatile
    private var lastMatchedContentResult = true

    /**
     * One consistent snapshot of the active reference: episode, digest and matched position read
     * from the SAME immutable publication. Reading matchedReferenceTime and activeReferenceVersion
     * separately lets a reset/rebind or a same-episode reference replacement between the two reads
     * pair an OLD position with a NEW digest -- provenance for a moment the new map never measured.
     * The digest is published together with the mapping entries, so one volatile read binds all
     * three and a replacement is visible only as a whole new snapshot. Null when there is no active
     * mapping; null position when the playback time is not within matched content, which the caller
     * must treat as "no provenance this instant" rather than "provenance without a position".
     */
    data class ActiveReference(
        val episodeUuid: String,
        val referenceVersion: String?,
        val matchedReferenceTimeMs: Long?,
    )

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

    private fun matchedReferenceTimeFrom(entries: List<TimeMappingEntry>, forPlaybackTimeMs: Int): Double? {
        val playbackTimeSec = forPlaybackTimeMs / 1000.0
        if (!isWithinMatchedContent(playbackTimeSec, entries, allowTrailingGrace = !isLiveEdgeUnmatched(entries))) {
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
        return interpolate(
            time = playbackTimeSec,
            entries = entries,
            keySelector = { it.playbackTime },
            valueSelector = { it.referenceTime },
        )
    }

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

    private fun resetState() {
        generationJob?.cancel()
        generationJob = null
        downloadObserverJob?.cancel()
        downloadObserverJob = null
        mapping.reset()
        // Cleared BEFORE publishSnapshot so the published snapshot never carries the old episode's
        // provenance after a reset.
        activeEpisodeUuid = null
        activeReferenceVersion = null
        debugRejections.clear()
        debugRejectionsSnapshot = emptyList()
        publishSnapshot()
        tapFrontierSec = Double.NaN
        catchUpJob?.cancel()
        catchUpJob = null
        currentEpisodeUuid = null
        preparingEpisodeUuid = null
        currentAudioFilePath = null
        currentSharedCacheKey = null
        currentDurationSec = 0.0
        currentReferenceData = null
        currentReferenceFilePath = null
        currentReference = null
        currentMatcher?.close()
        currentMatcher = null
        cloudMatcher?.close()
        cloudMatcher = null
        cloudFirstMappingLogged = false
        hasReachedActive = false
        hasTrackedFailure = false
        preparationStartMs = 0
        currentIsStreaming = false
        currentEager = false
        currentTrigger = PrepareTrigger.PLAYBACK
        retainedTrigger = null
    }

    /** Test seam: bind the active episode/digest the way a reference bind would. */
    internal fun setActiveReferenceForTest(episodeUuid: String?, referenceVersion: String?) {
        activeEpisodeUuid = episodeUuid
        activeReferenceVersion = referenceVersion
    }

    /** Test seam: run the same state reset a rebind/stop does. */
    internal fun resetStateForTest() = resetState()

    /** Test seam: replace the mapping entries the way a fresh map publication would. */
    internal fun replaceMappingForTest(entries: List<TimeMappingEntry>) = mapping.replaceAll(entries)

    private fun retainTrigger(trigger: PrepareTrigger) {
        if (trigger == PrepareTrigger.CHAT || trigger == PrepareTrigger.BOOKMARK) {
            retainedTrigger = trigger
        }
    }

    /**
     * Eager full-file mapping only makes sense on mobile, for episodes with generated chapters,
     * and only for local downloads. Everything else builds the map from the player's PCM tap
     * plus the bounded on-demand resolver, so nothing is ever downloaded twice.
     */
    private suspend fun shouldRunEagerPass(episodeUuid: String, isDownloaded: Boolean): Boolean {
        if (Util.getAppPlatform(context) != AppPlatform.Phone) return false
        if (decodePolicy.current() != FingerprintPolicy.PLATFORM) return false
        return computeEager(
            isGeneratedChaptersAllowed = generatedChaptersAvailability.isAllowed(),
            hasGeneratedChapters = chapterManager.get().hasGeneratedChapters(episodeUuid),
            isDownloaded = isDownloaded,
        )
    }

    private suspend fun prepareForEpisode(
        gen: Long,
        episodeUuid: String,
        podcastUuid: String,
        audioSource: String?,
        sharedCacheKey: String?,
        isDownloaded: Boolean,
        durationSec: Double,
        trigger: PrepareTrigger,
    ) {
        if (Util.getAppPlatform(context) != AppPlatform.Phone) {
            markUnavailable(reason = "unsupported_platform", isStreaming = !isDownloaded, episodeUuid = episodeUuid)
            Timber.d("FingerprintTimingManager: unsupported platform")
            return
        }

        if (decodePolicy.current() == FingerprintPolicy.DISABLED) {
            markUnavailable(reason = "unsupported_device", isStreaming = !isDownloaded, episodeUuid = episodeUuid)
            Timber.d("FingerprintTimingManager: unsupported device")
            return
        }

        if (durationSec <= 0) {
            markUnavailable(reason = "invalid_duration", isStreaming = !isDownloaded, episodeUuid = episodeUuid)
            Timber.d("FingerprintTimingManager: invalid duration for $episodeUuid")
            return
        }

        if (audioSource == null) {
            // Neither downloaded nor streamable, so isStreaming would be misleading here.
            markUnavailable(reason = "no_audio_source", episodeUuid = episodeUuid)
            Timber.d("FingerprintTimingManager: no audio source for $episodeUuid")
            return
        }

        if (playbackManager.isPlaybackRemote()) {
            // The player decodes remotely, so there is no local PCM to fingerprint.
            markUnavailable(reason = "remote_playback", isStreaming = !isDownloaded, episodeUuid = episodeUuid)
            Timber.d("FingerprintTimingManager: remote playback")
            return
        }

        val eager = shouldRunEagerPass(episodeUuid, isDownloaded)
        mutex.withLock {
            if (gen != generation) return
            currentTrigger = trigger
            currentEpisodeUuid = episodeUuid
            activeEpisodeUuid = episodeUuid
            currentAudioFilePath = audioSource
            currentSharedCacheKey = sharedCacheKey
            currentDurationSec = durationSec
            currentIsStreaming = !isDownloaded
            currentEager = eager
            preparationStartMs = SystemClock.elapsedRealtime()
        }
        eventHorizon.track(
            SyncedTranscriptsPreparationStartedEvent(
                episodeDurationSeconds = durationSec.toLong(),
                isStreaming = !isDownloaded,
                episodeUuid = episodeUuid,
            ),
        )

        // Cloud-alignment reference data (Auris cloud fingerprints), fetched
        // independently of the transcript-sync reference below.
        mutex.withLock {
            if (gen != generation) return
            cloudMatcher = null
            cloudReferenceInUse = null
        }
        val cloudBaseUrl = cloudConfig.baseUrl()
        if (cloudBaseUrl.isNotBlank()) {
            val resolved = resolveCloudReference(cloudBaseUrl, episodeUuid, podcastUuid)
            val matcher = resolved?.let { cloudFetcher.buildMatcher(it.payload) }
            // The fetch suspended: a newer preparation may own the manager now. Installing this
            // reference then would tag the new episode's mapping with another episode's identity
            // and score its windows against the wrong reference.
            mutex.withLock {
                if (gen != generation) {
                    matcher?.close()
                    return
                }
                cloudReferenceInUse = resolved
                cloudMatcher = matcher
            }
        } else {
            Timber.d("FingerprintTimingManager: cloud alignment off — no gateway URL (cutover inactive) for $episodeUuid")
            fingerprintSource(episodeUuid, source = "fallback", reason = "cloud-disabled", status = "skipped")
        }

        // Try loading cached reference from disk. A reference cached while streaming is still valid
        // after a download; adopt it into the sidecar instead of refetching.
        val cachedData = if (isDownloaded) {
            referenceRetriever.loadReferenceData(audioSource)
                ?: referenceRetriever.loadCachedReference(episodeUuid)?.also { referenceRetriever.saveReferenceData(it, audioSource) }
        } else {
            referenceRetriever.loadCachedReference(episodeUuid)
        }
        if (cachedData != null) {
            val reference = ReferenceFingerprint.decode(cachedData, ReferenceFingerprint.TRANSCRIPT_FORMAT)
            if (reference != null) {
                configureForReference(gen, reference, cachedData, audioSource, episodeUuid)
                return
            }
        }

        // Fetch from server
        _stateFlow.value = State.Preparing
        Timber.d("FingerprintTimingManager: fetching reference from server for $episodeUuid")

        val baseUrl = transcriptBaseUrl
        val fetchResult = referenceRetriever.fetchReferenceData(baseUrl, podcastUuid, episodeUuid, trigger.downloadTrigger)
        if (gen != generation) return

        val referenceData = when (fetchResult) {
            is FingerprintReferenceRetriever.FetchResult.Success -> fetchResult.data

            is FingerprintReferenceRetriever.FetchResult.NotFound -> {
                if (cloudMatcher == null) {
                    markUnavailable(reason = "no_reference", isStreaming = !isDownloaded, episodeUuid = episodeUuid)
                    Timber.d("FingerprintTimingManager: no reference available for $episodeUuid")
                    return
                }
                Timber.d("FingerprintTimingManager: transcript reference missing; cloud-only alignment for $episodeUuid")
                startCloudOnly(gen, audioSource, episodeUuid)
                return
            }

            // A transient fetch failure marks Failed rather than Unavailable, so reopening the
            // transcript can retry it.
            is FingerprintReferenceRetriever.FetchResult.Error -> {
                markFailed(IOException("reference fetch failed"), stage = "reference_fetch")
                Timber.d("FingerprintTimingManager: reference fetch failed for $episodeUuid")
                return
            }
        }

        val reference = ReferenceFingerprint.decode(referenceData, ReferenceFingerprint.TRANSCRIPT_FORMAT)
        if (reference == null) {
            if (cloudMatcher == null) {
                markUnavailable(reason = "reference_decode_failed", isStreaming = !isDownloaded, episodeUuid = episodeUuid)
                Timber.d("FingerprintTimingManager: failed to decode reference for $episodeUuid")
                return
            }
            Timber.d("FingerprintTimingManager: transcript reference undecodable; cloud-only alignment for $episodeUuid")
            startCloudOnly(gen, audioSource, episodeUuid)
            return
        }

        if (isDownloaded) {
            referenceRetriever.saveReferenceData(referenceData, audioSource)
        } else {
            referenceRetriever.saveCachedReference(episodeUuid, referenceData)
        }
        configureForReference(gen, reference, referenceData, audioSource, episodeUuid)
    }

    private suspend fun configureForReference(
        gen: Long,
        reference: ReferenceFingerprint,
        referenceData: ByteArray,
        audioFilePath: String,
        episodeUuid: String,
    ) {
        val matcher = buildMatcher(reference)
        if (matcher == null) {
            if (cloudMatcher == null) {
                markUnavailable(reason = "no_checkpoints", isStreaming = currentIsStreaming, episodeUuid = episodeUuid)
                Timber.d("FingerprintTimingManager: no usable checkpoints for $episodeUuid")
                return
            }
            Timber.d("FingerprintTimingManager: transcript reference has no checkpoints; cloud-only alignment for $episodeUuid")
            startCloudOnly(gen, audioFilePath, episodeUuid, reference)
            return
        }

        Timber.d(
            "FingerprintTimingManager: reference for $episodeUuid — " +
                "totalDuration=${reference.totalDuration}s, " +
                "${matcher.count()} checkpoints",
        )

        // Try loading mapping cache (only for local files)
        val refPath = FingerprintReferenceRetriever.referencePath(audioFilePath)
        val isLocalFile = !audioFilePath.startsWith("http://") && !audioFilePath.startsWith("https://")
        val cached = if (isLocalFile) {
            FingerprintMappingCache.load(
                audioFilePath = audioFilePath,
                referenceFilePath = refPath,
                referenceData = referenceData,
                aurisIdentity = cloudReferenceInUse?.let { AurisReferenceIdentity(it.format, it.payloadHash) },
            )
        } else {
            null
        }

        // THE PROVENANCE IS THE ACTIVE MAP'S OWN REFERENCE BYTES: exactly the data the mapping
        // cache validates and a fresh map is built from. Hashed BEFORE taking the lock, since the
        // digest is over the whole reference file.
        val referenceVersion = FingerprintMappingCache.referenceDataVersion(referenceData)
        mutex.withLock {
            if (gen != generation) {
                matcher.close()
                return
            }
            currentReferenceData = referenceData
            activeReferenceVersion = referenceVersion
            currentReferenceFilePath = refPath
            currentReference = reference
            currentMatcher = matcher
            _stateFlow.value = State.Preparing
            if (cached != null) {
                mapping.replaceAll(cached.entries)
                publishSnapshot()
                mapping.lastTrusted = cached.entries.lastOrNull()
                markActive(cached.entries.size)
                Timber.d("FingerprintTimingManager: loaded mapping from cache for $episodeUuid (${cached.entries.size} entries)")
                return
            }
        }

        // A downloaded episode with generated chapters gets a full local decode so the whole map is
        // available for chapter alignment; everything else builds the map from the player's PCM tap.
        mutex.withLock {
            if (gen != generation) return
            if (currentEager) {
                startEagerLocalDecode(gen, audioFilePath, matcher, episodeUuid)
            } else {
                startTapCollection(gen, matcher)
            }
        }
    }

    /**
     * Starts mapping when only the cloud reference is available (no usable
     * transcript reference). A downloaded episode that passed the eager gate is decoded
     * ahead of playback instead of waiting for the PCM tap; streaming (and any episode
     * that failed the gate) keeps the tap path. The Rust matcher stays null either way:
     * the Auris matcher is what the decode scores.
     */
    private suspend fun startCloudOnly(
        gen: Long,
        audioFilePath: String,
        episodeUuid: String,
        reference: ReferenceFingerprint? = null,
    ) {
        mutex.withLock {
            if (gen != generation) return
            currentReferenceData = null
            activeReferenceVersion = null
            currentReferenceFilePath = null
            currentReference = reference
            currentMatcher = null
            _stateFlow.value = State.Preparing
            // Republish WITHOUT the digest: a cloud-only turn has no active map, and the last
            // published snapshot must not keep naming one after this transition.
            publishSnapshot()
            val aurisMatcher = cloudMatcher
            if (currentEager && !currentIsStreaming && aurisMatcher != null) {
                // Null matcher: the decode loop scores the Auris matcher itself; handing it here
                // as well would score every window twice and duplicate anchors.
                startEagerLocalDecode(gen, audioFilePath, null, episodeUuid)
            } else {
                startTapCollection(gen, null)
            }
        }
    }

    /** Must be called under [mutex]. A null [matcher] scores only the Auris reference. */
    private fun startEagerLocalDecode(gen: Long, audioFilePath: String, matcher: CheckpointMatcher?, episodeUuid: String) {
        generationJob?.cancel()
        generationJob = scope.launch(decodeDispatcher) {
            try {
                streamFingerprint(gen, audioFilePath, matcher, episodeUuid, startingAt = 0.0)
                if (gen == generation) {
                    persistMappingCacheIfFull()
                }
            } catch (_: CancellationException) {
                Timber.d("FingerprintTimingManager: eager fingerprint decode cancelled")
            } catch (e: Exception) {
                Timber.w(e, "FingerprintTimingManager: eager fingerprint decode failed")
                if (gen == generation && state !is State.Active) {
                    markFailed(e, stage = "fingerprint_stream")
                }
            }
        }
    }

    /** Must be called under [mutex]. */
    private fun startTapCollection(gen: Long, matcher: CheckpointMatcher?) {
        generationJob?.cancel()
        generationJob = scope.launch(decodeDispatcher) {
            var streamer: StreamingWindowedFingerprinter? = null
            var streamStartSec = 0.0
            var expectedNextSec = 0.0
            var sampleRate = 0
            var channelCount = 0
            try {
                pcmTap.chunks.collect { chunk ->
                    if (gen != generation) throw CancellationException("Fingerprint tap superseded")
                    val frames = chunkFrames(chunk)
                    if (frames == 0) return@collect
                    val isContinuous = streamer != null &&
                        chunk.sampleRate == sampleRate &&
                        chunk.channelCount == channelCount &&
                        abs(chunk.positionSec - expectedNextSec) <= FingerprintConstants.TAP_CONTINUITY_TOLERANCE_SECONDS
                    if (!isContinuous) {
                        streamer?.let { finishTapStreamer(gen, it, matcher, streamStartSec) }
                        Timber.d("FingerprintTimingManager: tap stream started at %.1fs", chunk.positionSec)
                        // ONE fingerprinter feeds both references: the transcript matcher and the
                        // Auris matcher score the same windows, because both hold the values this
                        // library computes.
                        streamer = if (matcher != null || cloudMatcher != null) {
                            fingerprinterFactory.create(chunk.sampleRate, chunk.channelCount)
                        } else {
                            null
                        }
                        streamStartSec = chunk.positionSec
                        sampleRate = chunk.sampleRate
                        channelCount = chunk.channelCount
                        tapFrontierSec = Double.NaN
                        if (matcher != null) {
                            maybeStartCatchUpResolve(gen, chunk.positionSec)
                        }
                    }
                    val samples = chunkToFloatSamples(chunk)
                    val activeStreamer = streamer
                    if (activeStreamer != null) {
                        val windows = activeStreamer.pushSamplesF32(samples, chunk.channelCount.toUShort())
                        if (windows.isNotEmpty()) {
                            tapFrontierSec = streamStartSec + windows.last().timestampMs.toDouble() / 1000.0
                            mutex.withLock {
                                if (gen != generation) throw CancellationException("Fingerprint tap superseded")
                                if (matcher != null) processMatches(windows, matcher, streamStartSec)
                                processCloudMatches(windows, streamStartSec)
                            }
                        }
                    } else if (samples.isNotEmpty()) {
                        tapFrontierSec = chunk.positionSec + frames.toDouble() / chunk.sampleRate
                    }
                    expectedNextSec = chunk.positionSec + frames.toDouble() / chunk.sampleRate
                }
            } catch (_: CancellationException) {
                Timber.d("FingerprintTimingManager: tap collection cancelled")
            } catch (e: Exception) {
                Timber.w(e, "FingerprintTimingManager: tap collection failed")
                if (gen == generation && state !is State.Active) {
                    markFailed(e, stage = "pcm_tap")
                }
            } finally {
                streamer?.close()
            }
        }
    }

    /**
     * One-shot faster-than-realtime decode of the first [FingerprintConstants.TAP_CATCH_UP_SECONDS]
     * after a tap stream (re)start, so anchors reach the new playhead ~a second after a seek instead
     * of a full window later. Reads through the player cache, which is buffering this exact region.
     */
    private fun maybeStartCatchUpResolve(gen: Long, startSec: Double) {
        if (currentEager) return
        if (decodePolicy.current() != FingerprintPolicy.PLATFORM) return
        if (isWithinMatchedContent(startSec, snapshotPlaybackToReference)) return
        catchUpJob?.cancel()
        catchUpJob = scope.launch(Dispatchers.IO) {
            try {
                var reference: ReferenceFingerprint? = null
                var audioSource: String? = null
                var episodeUuid: String? = null
                var cacheKey: String? = null
                var isStreaming = false
                mutex.withLock {
                    if (gen != generation) return@launch
                    reference = currentReference
                    audioSource = currentAudioFilePath
                    episodeUuid = currentEpisodeUuid
                    cacheKey = currentSharedCacheKey
                    isStreaming = currentIsStreaming
                }
                val ref = reference ?: return@launch
                val audio = audioSource ?: return@launch
                val uuid = episodeUuid ?: return@launch
                val blocked = shouldBlockOnDemandResolve(
                    isDownloaded = !isStreaming,
                    warnOnMeteredNetwork = settings.warnOnMeteredNetwork.value,
                    isUnmetered = { Network.isUnmeteredConnection(context) },
                )
                if (blocked) return@launch
                val matcher = buildMatcher(ref) ?: return@launch
                val acc = MappingAccumulator()
                activeResolves.incrementAndGet()
                try {
                    matcher.use {
                        withTimeoutOrNull(FingerprintConstants.ON_DEMAND_DECODE_TIMEOUT_MS) {
                            streamFingerprintBounded(
                                audioFilePath = audio,
                                matcher = it,
                                startingAt = alignToWindowGrid(startSec),
                                endingAt = startSec + FingerprintConstants.TAP_CATCH_UP_SECONDS,
                                targetReferenceSec = Double.MAX_VALUE,
                                acc = acc,
                                cacheKey = cacheKey,
                                // The player is buffering this exact region; follow its cache
                                // instead of racing it with a duplicate fetch.
                                followPlayerCache = true,
                            )
                        }
                    }
                } finally {
                    activeResolves.decrementAndGet()
                }
                if (acc.playbackToReference.isNotEmpty()) {
                    mergeResolvedAnchors(uuid, acc.playbackToReference)
                    Timber.d(
                        "FingerprintTimingManager: catch-up mapped %d anchors at %.1fs",
                        acc.playbackToReference.size,
                        startSec,
                    )
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Timber.d(e, "FingerprintTimingManager: catch-up decode failed")
            }
        }
    }

    private suspend fun finishTapStreamer(
        gen: Long,
        streamer: StreamingWindowedFingerprinter,
        matcher: CheckpointMatcher?,
        streamStartSec: Double,
    ) {
        try {
            val tail = streamer.flush()
            if (tail.isNotEmpty()) {
                mutex.withLock {
                    if (gen != generation) throw CancellationException("Fingerprint tap superseded")
                    if (matcher != null) processMatches(tail, matcher, streamStartSec)
                    processCloudMatches(tail, streamStartSec)
                }
            }
        } finally {
            streamer.close()
        }
    }

    private fun chunkFrames(chunk: FingerprintPcmTap.PcmChunk): Int {
        val bytesPerSample = if (chunk.encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val bytesPerFrame = bytesPerSample * chunk.channelCount
        return if (bytesPerFrame > 0) chunk.data.size / bytesPerFrame else 0
    }

    private fun chunkToFloatSamples(chunk: FingerprintPcmTap.PcmChunk): List<Float> {
        val buffer = ByteBuffer.wrap(chunk.data).order(ByteOrder.nativeOrder())
        return if (chunk.encoding == C.ENCODING_PCM_FLOAT) {
            val floatBuffer = buffer.asFloatBuffer()
            val result = FloatArray(floatBuffer.remaining())
            floatBuffer.get(result)
            FloatArrayList(result)
        } else {
            val shortBuffer = buffer.asShortBuffer()
            val shorts = ShortArray(shortBuffer.remaining())
            shortBuffer.get(shorts)
            val result = FloatArray(shorts.size)
            for (i in shorts.indices) {
                result[i] = shorts[i] / 32768f
            }
            FloatArrayList(result)
        }
    }

    class AudioOpenException(cause: Exception) : Exception(cause)
    class AudioUnavailableException(message: String) : Exception(message)

    class AudioStream(
        val extractor: MediaExtractor,
        val codec: MediaCodec,
        val format: MediaFormat,
        val sampleRate: Int,
        val channelCount: Int,
        val startSec: Double,
        private val cacheSource: AutoCloseable? = null,
    ) : AutoCloseable {
        fun start() {
            // Request float PCM output. If the codec doesn't support it,
            // it falls back to 16-bit; we detect the actual format below.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_FLOAT)
            codec.configure(format, null, null, 0)
            codec.start()
        }

        override fun close() {
            // Skip stop(): release() works from any state and the Executing→Idle transition crashes some OMX decoders.
            runCatching { codec.release() }.onFailure { Timber.d(it, "FingerprintTimingManager: codec release failed") }
            runCatching { extractor.release() }.onFailure { Timber.d(it, "FingerprintTimingManager: extractor release failed") }
            runCatching { cacheSource?.close() }.onFailure { Timber.d(it, "FingerprintTimingManager: cache source close failed") }
        }
    }

    private suspend fun streamFingerprint(
        gen: Long,
        audioFilePath: String,
        matcher: CheckpointMatcher?,
        episodeUuid: String,
        startingAt: Double,
        openStream: suspend () -> AudioStream = {
            val callerJob = currentCoroutineContext().job
            audioStreamOpener.open(audioFilePath, startingAt, currentSharedCacheKey, { gen == generation && callerJob.isActive })
        },
        newStreamer: (AudioStream) -> StreamingWindowedFingerprinter = { stream ->
            fingerprinterFactory.create(stream.sampleRate, stream.channelCount)
        },
    ) {
        val isRemoteUrl = audioFilePath.startsWith("http://") || audioFilePath.startsWith("https://")
        val stream = try {
            openStream()
        } catch (e: AudioUnavailableException) {
            Timber.w("FingerprintTimingManager: ${e.message}")
            markUnavailable(reason = "audio_unavailable", isStreaming = isRemoteUrl, episodeUuid = episodeUuid)
            return
        } catch (e: AudioOpenException) {
            Timber.w(e, "FingerprintTimingManager: failed to open audio file")
            markFailed(e.cause ?: e, stage = "audio_open")
            return
        }

        stream.use {
            stream.start()

            val streamer = newStreamer(stream)

            try {
                decodeAndFingerprint(
                    stream = stream,
                    gen = gen,
                    streamer = streamer,
                    startOffset = stream.startSec,
                    endingAt = null,
                    yieldToResolves = true,
                ) { windows ->
                    mutex.withLock {
                        if (gen != generation) throw CancellationException("Fingerprint stream superseded")
                        if (matcher != null) processMatches(windows, matcher, stream.startSec)
                        processCloudMatches(windows, stream.startSec)
                    }
                }

                // Flush remaining windows
                val tail = streamer.flush()
                if (tail.isNotEmpty()) {
                    mutex.withLock {
                        if (gen != generation) throw CancellationException("Fingerprint stream superseded")
                        if (matcher != null) processMatches(tail, matcher, stream.startSec)
                        processCloudMatches(tail, stream.startSec)
                    }
                }
            } finally {
                streamer.close()
            }
        }
    }

    private suspend fun decodeAndFingerprint(
        stream: AudioStream,
        gen: Long,
        streamer: StreamingWindowedFingerprinter,
        startOffset: Double,
        endingAt: Double?,
        yieldToResolves: Boolean = false,
        stopWhen: (() -> Boolean)? = null,
        onWindows: suspend (List<WindowedFingerprint>) -> Unit,
    ) {
        val extractor = stream.extractor
        val codec = stream.codec
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var stopRequested = false
        val timeoutUs = FingerprintConstants.CODEC_TIMEOUT_US
        // Default to 16-bit (safest assumption). Updated when the codec
        // reports its actual format via INFO_OUTPUT_FORMAT_CHANGED.
        var isOutputFloat = false

        while (true) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) throw CancellationException("Fingerprint stream superseded")

            // An on-demand resolve is on a tight user-facing budget; give it the decode headroom.
            if (yieldToResolves) {
                while (activeResolves.get() > 0) {
                    delay(FingerprintConstants.RESOLVE_YIELD_POLL_MS)
                    currentCoroutineContext().ensureActive()
                    if (gen != generation) throw CancellationException("Fingerprint stream superseded")
                }
            }

            // Feed input
            if (!inputDone) {
                val inputIndex = codec.dequeueInputBuffer(timeoutUs)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)!!
                    val bytesRead = extractor.readSampleData(inputBuffer, 0)
                    if (bytesRead < 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, bytesRead, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            // Read decoded output
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val actualFormat = codec.outputFormat
                    val encoding = if (actualFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        actualFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else {
                        android.media.AudioFormat.ENCODING_PCM_16BIT
                    }
                    isOutputFloat = encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    Timber.d("FingerprintTimingManager: codec output encoding=${if (isOutputFloat) "float" else "int16"}")
                }

                outputIndex >= 0 -> {
                    val isEos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0

                    // Never hold a buffer across onWindows suspending or an extraction throw, OMX decoders crash on it.
                    val samples = try {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            extractFloatSamples(outputBuffer, bufferInfo, isOutputFloat)
                        } else {
                            emptyList()
                        }
                    } finally {
                        runCatching { codec.releaseOutputBuffer(outputIndex, false) }.onFailure {
                            Timber.d(it, "FingerprintTimingManager: codec releaseOutputBuffer failed")
                        }
                    }
                    if (samples.isNotEmpty()) {
                        val windows = streamer.pushSamplesF32(samples, stream.channelCount.toUShort())
                        if (windows.isNotEmpty()) {
                            onWindows(windows)
                            if (stopWhen?.invoke() == true) {
                                stopRequested = true
                            }
                        }
                    }
                    if (isEos || stopRequested) break
                    if (endingAt != null && startOffset + streamer.durationMs().toDouble() / 1000.0 >= endingAt) break
                }
            }
        }
    }

    // The uniffi binding wants List<Float>; a FloatArray view keeps samples unboxed until the
    // FFI boundary instead of materialising an ArrayList of boxed floats per decoded buffer.
    private class FloatArrayList(private val values: FloatArray) : AbstractList<Float>() {
        override val size get() = values.size
        override fun get(index: Int): Float = values[index]
    }

    private fun extractFloatSamples(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        isFloatPcm: Boolean,
    ): List<Float> {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)

        val byteOrder = buffer.order()
        buffer.order(ByteOrder.nativeOrder())

        return try {
            if (isFloatPcm) {
                val floatBuffer = buffer.asFloatBuffer()
                val floatCount = floatBuffer.remaining()
                if (floatCount == 0) return emptyList()
                val result = FloatArray(floatCount)
                floatBuffer.get(result)
                FloatArrayList(result)
            } else {
                // 16-bit PCM: convert to normalized float [-1.0, 1.0]
                val shortBuffer = buffer.asShortBuffer()
                val shortCount = shortBuffer.remaining()
                if (shortCount == 0) return emptyList()
                val shorts = ShortArray(shortCount)
                shortBuffer.get(shorts)
                val result = FloatArray(shortCount)
                for (i in 0 until shortCount) {
                    result[i] = shorts[i] / 32768f
                }
                FloatArrayList(result)
            }
        } finally {
            buffer.order(byteOrder)
        }
    }

    /**
     * Scores the library's windows against the Auris reference and feeds accepted candidates
     * through the same drift filter as the transcript path.
     */
    private fun processCloudMatches(windows: List<WindowedFingerprint>, startOffset: Double) {
        val cloudMatcher = cloudMatcher ?: return
        val isDebug = debugTrackingEnabled || FeatureFlag.isEnabled(Feature.SYNCED_TRANSCRIPT_DEBUG)

        for (window in windows) {
            val absolutePlaybackTime = startOffset + window.timestampMs.toDouble() / 1000.0
            val matches = cloudMatcher.findTopMatches(
                window.hashes,
                FingerprintConstants.REFERENCE_CANDIDATES.toUInt(),
            )
            val accepted = ReferenceAcceptance.accept(matches)
            if (accepted == null) {
                val best = matches.firstOrNull()
                if (best != null && best.score >= FingerprintConstants.REFERENCE_ACCEPTANCE_SCORE) {
                    // Above the floor but not confident: a rejection worth recording. Below the
                    // floor the window is invisible, neither accepted nor rejected.
                    if (isDebug) recordDebugRejection(absolutePlaybackTime, best.score)
                }
                continue
            }

            val candidate = TimeMappingEntry(
                playbackTime = absolutePlaybackTime,
                referenceTime = accepted.referenceTimeSeconds,
                score = accepted.score,
            )
            val committed = consider(candidate, isDebug)
            // Log the first mapping the drift filter actually commits, not a
            // candidate it may reject (spec: the turn's context depends on it).
            if (committed > 0 && !cloudFirstMappingLogged) {
                cloudFirstMappingLogged = true
                Timber.d(
                    "FingerprintTimingManager: first cloud mapping committed — playback %.1fs, reference %.1fs, score %.2f",
                    absolutePlaybackTime,
                    accepted.referenceTimeSeconds,
                    accepted.score,
                )
            }
        }

        publishSnapshot()
        val coverage = snapshotPlaybackToReference.size
        if (coverage >= FingerprintConstants.MINIMUM_COVERAGE_FOR_ACTIVE) {
            markActive(coverage)
        }
        if (isDebug) {
            debugRejectionsSnapshot = debugRejections.toList()
        }
    }

    private fun processMatches(
        windows: List<WindowedFingerprint>,
        matcher: CheckpointMatcher,
        startOffset: Double,
    ) {
        val isDebug = debugTrackingEnabled || FeatureFlag.isEnabled(Feature.SYNCED_TRANSCRIPT_DEBUG)

        val sizeBefore = mapping.playbackToReference.size
        matchWindows(windows, matcher, startOffset, mapping) { rejected ->
            if (isDebug) recordDebugRejection(rejected.playbackTime, rejected.score)
        }

        val coverage = mapping.playbackToReference.size
        if (coverage != sizeBefore) {
            publishSnapshot()
            if (coverage >= FingerprintConstants.MINIMUM_COVERAGE_FOR_ACTIVE) {
                markActive(coverage)
            }
        }
        if (isDebug) {
            debugRejectionsSnapshot = debugRejections.toList()
        }
    }

    private fun matchWindows(
        windows: List<WindowedFingerprint>,
        matcher: CheckpointMatcher,
        startOffset: Double,
        acc: MappingAccumulator,
        onRejected: (TimeMappingEntry) -> Unit = {},
    ) {
        for (window in windows) {
            val absolutePlaybackTime = startOffset + window.timestampMs.toDouble() / 1000.0
            val matches = matcher.findTopMatches(window.hashes, 2u)
            val best = matches.firstOrNull()

            // Below floor — invisible (neither green nor red per iOS spec)
            if (best == null || best.score < FingerprintConstants.MATCH_SCORE_THRESHOLD) {
                continue
            }

            val runnerUpScore = matches.getOrNull(1)?.score ?: 0f
            val dominance = best.score - runnerUpScore
            val candidate = TimeMappingEntry(
                playbackTime = absolutePlaybackTime,
                referenceTime = best.timestamp.toDouble(),
                score = best.score,
            )

            // Passes floor but fails anchor threshold or dominance → rejection (red)
            if (best.score < FingerprintConstants.DRIFT_ANCHOR_SCORE_THRESHOLD ||
                dominance < FingerprintConstants.DRIFT_SCORE_DOMINANCE_GAP
            ) {
                onRejected(candidate)
                continue
            }

            acc.consider(candidate, onRejected)
        }
    }

    private fun persistMappingCacheIfFull() {
        val audioPath = currentAudioFilePath ?: return
        if (audioPath.startsWith("http://") || audioPath.startsWith("https://")) return
        val refPath = currentReferenceFilePath ?: return
        val refData = currentReferenceData ?: return
        val refDuration = currentReference?.totalDuration ?: return

        val entries = snapshotPlaybackToReference
        FingerprintMappingCache.save(
            entries = entries,
            audioFilePath = audioPath,
            referenceFilePath = refPath,
            referenceData = refData,
            referenceDuration = refDuration,
            aurisIdentity = cloudReferenceInUse?.let { AurisReferenceIdentity(it.format, it.payloadHash) },
        )
    }

    internal fun consider(
        candidate: TimeMappingEntry,
        isDebug: Boolean = debugTrackingEnabled || FeatureFlag.isEnabled(Feature.SYNCED_TRANSCRIPT_DEBUG),
    ): Int {
        val inserted = mapping.consider(candidate) { rejected ->
            if (isDebug) recordDebugRejection(rejected.playbackTime, rejected.score)
            Timber.d("FingerprintTimingManager: drift filter rejected candidate at playback ${rejected.playbackTime}s")
        }
        if (isDebug) debugRejectionsSnapshot = debugRejections.toList()
        return inserted
    }

    private fun recordDebugRejection(playbackTime: Double, score: Float?) {
        debugRejections.add(DebugRejection(playbackTime, score))
        if (debugRejections.size > FingerprintConstants.DEBUG_REJECTION_CAP) {
            debugRejections.removeAt(0)
        }
    }

    internal fun insertMapping(entry: TimeMappingEntry) {
        mapping.insert(entry)
    }

    /** Publish an immutable snapshot of the mapping lists for lock-free reads. */
    private fun publishSnapshot() {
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

    /** Test seam: insert a mapping directly. Must only be called from single-threaded tests. */
    @VisibleForTesting
    fun insert(mapping: TimeMappingEntry) {
        insertMapping(mapping)
        publishSnapshot()
    }

    /** Test seam: route candidates through the drift filter. Must only be called from single-threaded tests. */
    @VisibleForTesting
    fun stubMatches(entries: List<TimeMappingEntry>) {
        for (entry in entries) {
            consider(entry)
        }
        publishSnapshot()
        debugRejectionsSnapshot = debugRejections.toList()
    }

    companion object {
        /**
         * Reference→playback conversion over an explicit map, so a whole sequence can be placed
         * against ONE snapshot.
         *
         * COVERED ONLY INSIDE A BRACKET: an inserted ad sits between anchors that are close in
         * reference time but far apart in playback time, and past the last anchor nothing says where
         * the target lies. `densePlaybackSec` applies the covered rule the spec states -- the
         * bracketing anchors no more than `HIGHLIGHT_MAX_GAP_SECONDS` apart on EACH clock, and no
         * answer at all outside the anchors.
         */
        internal fun playbackTimeMs(forReferenceTime: Double, entries: List<TimeMappingEntry>): Int? {
            val result = densePlaybackSec(
                referenceTimeSec = forReferenceTime,
                entries = entries,
                allowTrailingGrace = false,
            ) ?: return null
            return (result * 1000).toInt()
        }

        /**
         * Reference→playback conversion for a position that may not be covered: the covered read
         * when the target is bracketed, otherwise its own reference time plus the offset the map has
         * already observed at the nearest covered point before it. Interpolating across an ad is
         * wrong, but so is dropping the ad offset -- that would slide everything after an ad earlier
         * by the ad's length. Null only when there is no map at all.
         */
        internal fun estimateUncovered(forReferenceTime: Double, entries: List<TimeMappingEntry>): Int? {
            playbackTimeMs(forReferenceTime, entries)?.let { return it }
            val nearest = entries
                .filter { it.referenceTime <= forReferenceTime }
                .maxByOrNull { it.referenceTime }
                ?: return null
            return ((forReferenceTime + (nearest.playbackTime - nearest.referenceTime)) * 1000).toInt()
        }

        /** Core eager-pass gate (assumes the platform check already passed). */
        internal fun computeEager(
            isGeneratedChaptersAllowed: Boolean,
            hasGeneratedChapters: Boolean,
            isDownloaded: Boolean,
        ): Boolean = isGeneratedChaptersAllowed && hasGeneratedChapters && isDownloaded

        /** A chapter tap is user-initiated, so metered data is allowed unless the user asked to be warned. */
        internal fun shouldBlockOnDemandResolve(
            isDownloaded: Boolean,
            warnOnMeteredNetwork: Boolean,
            isUnmetered: () -> Boolean,
        ): Boolean = !isDownloaded && warnOnMeteredNetwork && !isUnmetered()

        internal fun shouldPrepareOnPlayback(
            isGeneratedChaptersAllowed: Boolean,
            hasGeneratedChapters: Boolean,
            warnOnMeteredNetwork: Boolean,
            isUnmetered: () -> Boolean,
        ): Boolean = isGeneratedChaptersAllowed &&
            hasGeneratedChapters &&
            !shouldBlockOnDemandResolve(isDownloaded = false, warnOnMeteredNetwork = warnOnMeteredNetwork, isUnmetered = isUnmetered)

        internal fun canRetryFailedPreparation(trigger: PrepareTrigger): Boolean = trigger == PrepareTrigger.TRANSCRIPT_VIEW || trigger == PrepareTrigger.CHAT

        fun interpolate(
            time: Double,
            entries: List<TimeMappingEntry>,
            keySelector: (TimeMappingEntry) -> Double,
            valueSelector: (TimeMappingEntry) -> Double,
        ): Double? {
            if (entries.isEmpty()) return null

            val last = entries.size - 1

            if (time <= keySelector(entries[0])) {
                val offset = time - keySelector(entries[0])
                return valueSelector(entries[0]) + offset
            }

            if (time >= keySelector(entries[last])) {
                val offset = time - keySelector(entries[last])
                return valueSelector(entries[last]) + offset
            }

            var lo = 0
            var hi = last
            while (lo < hi - 1) {
                val mid = (lo + hi) / 2
                if (keySelector(entries[mid]) <= time) {
                    lo = mid
                } else {
                    hi = mid
                }
            }

            val t0 = keySelector(entries[lo])
            val t1 = keySelector(entries[hi])
            val v0 = valueSelector(entries[lo])
            val v1 = valueSelector(entries[hi])

            val fraction = if (t1 > t0) (time - t0) / (t1 - t0) else 0.0
            return v0 + fraction * (v1 - v0)
        }

        /**
         * Audio region to decode for an on-demand resolve. The offset can run negative when the
         * reference audio carries ads this copy doesn't, so warm windows start at the estimate when
         * it sits before the reference time; cold resolves search forward and rely on slope-1
         * extrapolation for negative offsets.
         */
        internal fun searchWindow(referenceTimeSec: Double, estimatedPlaybackSec: Double?): SearchWindow {
            if (estimatedPlaybackSec == null) {
                return SearchWindow(
                    startSec = referenceTimeSec,
                    endSec = referenceTimeSec + FingerprintConstants.ON_DEMAND_COLD_BUDGET_SECONDS,
                )
            }
            val backstop = min(referenceTimeSec, estimatedPlaybackSec)
            val startSec = max(0.0, max(backstop, estimatedPlaybackSec - FingerprintConstants.ON_DEMAND_BACKWARD_MAX_SECONDS))
            val endSec = max(estimatedPlaybackSec, startSec) + FingerprintConstants.ON_DEMAND_FORWARD_BUDGET_SECONDS
            return SearchWindow(startSec, endSec)
        }

        /** True once a bounded resolve has committed anchors past the target, so further decoding adds nothing. */
        internal fun isResolveTargetCovered(acc: MappingAccumulator, targetReferenceSec: Double): Boolean {
            if (acc.playbackToReference.size < FingerprintConstants.ON_DEMAND_MIN_ANCHORS) return false
            val lastReference = acc.referenceToPlayback.last().referenceTime
            return lastReference >= targetReferenceSec + FingerprintConstants.ON_DEMAND_EARLY_EXIT_MARGIN_SECONDS
        }

        /**
         * Interpolated playback time when the mapping is dense around [referenceTimeSec], in both
         * timelines: anchors bracketing an ad boundary sit close in reference time but far apart in
         * playback time, and interpolating across the boundary would land inside the ad. Past the
         * last anchor a trailing grace of [FingerprintConstants.TAP_TRAILING_GRACE_SECONDS] is
         * allowed, since the tap-built map always lags the playhead by a window length.
         */
        internal fun densePlaybackSec(referenceTimeSec: Double, entries: List<TimeMappingEntry>, allowTrailingGrace: Boolean = true): Double? {
            if (entries.isEmpty()) return null
            var lo = 0
            var hi = entries.size
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (entries[mid].referenceTime <= referenceTimeSec) lo = mid + 1 else hi = mid
            }
            if (hi == 0) return null
            if (hi >= entries.size) {
                if (!allowTrailingGrace) return null
                if (referenceTimeSec - entries[entries.size - 1].referenceTime > FingerprintConstants.TAP_TRAILING_GRACE_SECONDS) return null
            } else {
                val prev = entries[hi - 1]
                val next = entries[hi]
                if (next.referenceTime - prev.referenceTime > FingerprintConstants.HIGHLIGHT_MAX_GAP_SECONDS) return null
                if (next.playbackTime - prev.playbackTime > FingerprintConstants.HIGHLIGHT_MAX_GAP_SECONDS) return null
            }
            return interpolate(
                time = referenceTimeSec,
                entries = entries,
                keySelector = { it.referenceTime },
                valueSelector = { it.playbackTime },
            )
        }

        /**
         * True when [playbackTime] is bracketed by two anchors ≤ [FingerprintConstants.HIGHLIGHT_MAX_GAP_SECONDS]
         * apart, or trails the newest anchor within [FingerprintConstants.TAP_TRAILING_GRACE_SECONDS] — the
         * tap-built map always lags the playhead by a window length.
         */
        fun isWithinMatchedContent(playbackTime: Double, entries: List<TimeMappingEntry>, allowTrailingGrace: Boolean = true): Boolean {
            if (entries.isEmpty()) return false
            var lo = 0
            var hi = entries.size
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (entries[mid].playbackTime <= playbackTime) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            if (hi >= entries.size) {
                return allowTrailingGrace &&
                    playbackTime - entries[entries.size - 1].playbackTime <= FingerprintConstants.TAP_TRAILING_GRACE_SECONDS
            }
            if (hi == 0) return false
            return (entries[hi].playbackTime - entries[hi - 1].playbackTime) <= FingerprintConstants.HIGHLIGHT_MAX_GAP_SECONDS
        }

        /** True once the tap's completed-window frontier has outrun the newest anchor by more than the odd missed match. */
        internal fun isLiveEdgeUnmatched(frontierSec: Double, lastAnchorPlaybackSec: Double?): Boolean {
            if (frontierSec.isNaN() || lastAnchorPlaybackSec == null) return false
            return frontierSec - lastAnchorPlaybackSec > FingerprintConstants.TAP_UNMATCHED_EDGE_SECONDS
        }

        fun alignToWindowGrid(time: Double): Double {
            val stride = FingerprintConstants.WINDOW_INTERVAL_MS / 1000.0
            if (stride <= 0) return max(0.0, time)
            return max(0.0, floor(time / stride) * stride)
        }
    }
}
