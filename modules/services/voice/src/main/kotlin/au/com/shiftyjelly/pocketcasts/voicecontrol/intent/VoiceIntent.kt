package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

sealed interface VoiceIntent {
    sealed interface Playback : VoiceIntent {
        data object Pause : Playback
        data object Resume : Playback
        data class SeekRelative(
            val deltaSeconds: Int?,
            val direction: String? = null,
        ) : Playback // deltaSeconds: null = no amount; direction: the requested direction; sink applies its own interval
        data class SeekAbsolute(val positionSeconds: Int) : Playback
        data object NextEpisode : Playback
    }

    sealed interface Effects : VoiceIntent {
        data class SetSpeed(val speed: Double) : Effects
        data class AdjustSpeed(val delta: Double) : Effects
        data class SetTrimMode(val mode: String) : Effects
        data class SetVolumeBoost(val enabled: Boolean) : Effects
        data object QueryEffects : Effects
    }

    sealed interface Volume : VoiceIntent {
        data class SetVolume(val volume: Int) : Volume
        data class AdjustVolume(val delta: Int) : Volume
        data object Query : Volume
    }

    sealed interface Sleep : VoiceIntent {
        data class Set(val minutes: Int) : Sleep
        data object EndOfEpisode : Sleep
        data object EndOfChapter : Sleep
        data class AddTime(val minutes: Int) : Sleep
        data object Cancel : Sleep
        data object QuerySleep : Sleep
    }

    sealed interface Chapter : VoiceIntent {
        data object NextChapter : Chapter
        data object PreviousChapter : Chapter
        data class ByIndex(val index: Int) : Chapter
        data class ByTitle(val query: String) : Chapter {
            val normalizedQuery: String = query.trim()
        }
        data class OpenLink(val index: Int) : Chapter
        data object QueryList : Chapter
        data object QueryCurrent : Chapter
        data object QueryCount : Chapter
        data object QueryNext : Chapter
    }

    sealed interface Bookmark : VoiceIntent {
        data class Add(val title: String? = null) : Bookmark
        data class Rename(val ref: String, val title: String) : Bookmark
        data class Play(val ref: String) : Bookmark
        data class Delete(val ref: String) : Bookmark
        data object DeleteAll : Bookmark
        data object QueryBookmarkList : Bookmark
        data object QueryBookmarkCount : Bookmark
        data object QueryNearby : Bookmark
    }

    sealed interface Queue : VoiceIntent {
        data class AddTop(val episode: String? = null) : Queue
        data class AddBottom(val episode: String? = null) : Queue
        data class Remove(val episode: String) : Queue
        data class MoveToTop(val episode: String) : Queue
        data class MoveToBottom(val episode: String) : Queue
        data object Clear : Queue
        data class RemoveByPodcast(val podcast: String) : Queue
        data class Sort(val sortOrder: String) : Queue
        data object QueryContents : Queue
        data object QueryQueueNext : Queue
        data object QueryLength : Queue
        data class QueryIsQueued(val episode: String) : Queue
    }

    sealed interface PlaybackQuery : VoiceIntent {
        data object WhatsPlaying : PlaybackQuery
        data object Position : PlaybackQuery
        data object TimeRemaining : PlaybackQuery
        data object CurrentPodcast : PlaybackQuery
        data object EpisodeDuration : PlaybackQuery
        data object PublishDate : PlaybackQuery
        data object EpisodeDescription : PlaybackQuery
        data object DownloadStatus : PlaybackQuery
        data object EpisodeTitle : PlaybackQuery
    }

    sealed interface StatsQuery : VoiceIntent {
        data class ListeningTime(val period: String? = null) : StatsQuery
        data class TopPodcasts(val period: String? = null) : StatsQuery
        data class EpisodesFinished(val period: String? = null) : StatsQuery
        data object ListeningStreak : StatsQuery
        data object SubscriptionCount : StatsQuery
        data object UnplayedTotal : StatsQuery
        data object DownloadStats : StatsQuery
        data class NewEpisodes(val timeframe: String? = null) : StatsQuery
        data object TimeSinceLastListen : StatsQuery
    }

    data class CloudRoute(
        val request: String,
        /**
         * The playback snapshot captured when the UTTERANCE STARTED, or null when nothing captured one.
         *
         * NULL IS "NO SNAPSHOT WAS TAKEN", which is NOT the same as an empty snapshot: a discovery turn
         * spoken with nothing playing legitimately captures an empty context, and an empty context must
         * not be read as "we never captured". Encoding the absence in the type is what lets the executor
         * fall back to a live reading ONLY for a dispatch that has no utterance boundary behind it, and
         * never re-sample a turn that genuinely captured "nothing was playing".
         */
        val context: PlaybackContext? = null,
        /**
         * The grace window this dispatch was issued under, stamped by whoever
         * dispatched it. Handling the command may extend that window only while
         * it is still current and still open: the turn outlives the window, and
         * without the identity an in-flight turn could hold a later session open
         * or act under its identity.
         */
        val windowGeneration: Long? = null,
        /**
         * An ALREADY PREPARED cloud turn this dispatch should send, for the controller retry path.
         *
         * When present the executor does NOT prepare a new request: it dispatches this one, so a retry
         * reuses its request ID, conversation handle and mode. Its [CloudRouteTurn.capturedOrigin]
         * decides which window the retry is validated against, which is why the retry refuses a window
         * that has since been superseded or closed rather than adopting the current one.
         */
        val preparedTurn: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn? = null,
        /**
         * PER-SPEECH IDENTITY (one failure per interrupt): the monotonic onset time of the
         * speech this utterance was captured in, stamped where the VAD fired and frozen by
         * the engine before recognition, carried to the cloud sink. The settlement gate
         * compares it against the sink's render time of the failure: speech that started
         * at or before the render is the late tail and is discarded; speech started after
         * submits. Null when unknown: the turn is not identifiable as a tail, so it submits.
         */
        val speechStartedAtMs: Long? = null,
        /**
         * The LOGICAL request this dispatch belongs to, when it is a retry of one.
         *
         * IDENTICAL WORDS ARE NOT THE SAME REQUEST: two separate user acts can say the same thing, and
         * each needs its own request ID and -- under its own origin -- its own CREATE or RESUME.
         * Retention keys on this identity, so a retry finds its turn while a fresh utterance saying the
         * same words prepares a new one.
         */
        val logicalRequestId: String? = null,
        /**
         * Whether this dispatch is a RETRY of [logicalRequestId] rather than its first attempt.
         *
         * The identity alone cannot say: the first attempt and its retry name the SAME logical request,
         * so an identity-only rule cannot tell "prepare this" from "reuse what I prepared". This flag
         * is the explicit selection, and it is what makes an unknown retry refusable -- a retry naming a
         * request never prepared is refused, while a first attempt naming one simply prepares it.
         */
        val isRetry: Boolean = false,
        /**
         * Who issued this dispatch. Separate from [windowGeneration] on purpose:
         * the generation decides whether the window is touched at all, the
         * origin records how the turn was selected. Both paths have one logical dispatch
         * per request; neither completion nor timer reset grants a second execution.
         */
        val origin: CloudRouteOrigin = CloudRouteOrigin.ModelCall,
        /** ASR source language supplied by the runtime, never by the intent model or app locale. */
        val sourceLanguage: String? = null,
    ) : VoiceIntent

    enum class CloudRouteOrigin { ModelCall, RoutingFailure }
}

/**
 * Supplies [logicalRequestId] only when a cloud turn has no identity yet. Existing request ownership is retained.
 *
 * Only a cloud turn carries a logical identity: it is the one dispatch that is prepared once and may be
 * retried, so it is the one whose identity a retry must reuse.
 */
fun VoiceIntent.withLogicalRequest(logicalRequestId: String): VoiceIntent = if (this is VoiceIntent.CloudRoute && this.logicalRequestId == null) copy(logicalRequestId = logicalRequestId) else this

data class PlaybackContext(
    /** The episode being played, or null when nothing is playing -- discovery with no subject. */
    val episodeId: String? = null,
    val podcastId: String? = null,
    val referencePositionMs: Long? = null,
    /** The play position, or null when there is no episode to have a position in. */
    val clientPositionMs: Long? = null,
    val recentReferencePositions: List<Long> = emptyList(),
    val previousReferencePositionMs: Long? = null,
    /**
     * SHA-256 of the reference data the ACTIVE mapping was built from (core `reference_asset_version`),
     * or null when no mapping is active. Missing provenance is ordinary: omitted on the wire, never
     * fetched or manufactured, and never a reason to block a turn.
     */
    val referenceAssetVersion: String? = null,
)
