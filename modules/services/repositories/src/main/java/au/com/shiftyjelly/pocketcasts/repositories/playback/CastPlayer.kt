package au.com.shiftyjelly.pocketcasts.repositories.playback

import android.net.Uri
import android.text.TextUtils
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode
import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.models.to.PlaybackEffects
import au.com.shiftyjelly.pocketcasts.models.type.UserEpisodeServerStatus
import au.com.shiftyjelly.pocketcasts.repositories.extensions.getArtworkUrl
import au.com.shiftyjelly.pocketcasts.repositories.podcast.UserEpisodeManager
import au.com.shiftyjelly.pocketcasts.repositories.stats.PlaybackStatsCollector
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadOptions
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

class CastPlayer(
    private val playbackStatsCollector: PlaybackStatsCollector,
    private val userEpisodeManager: UserEpisodeManager,
    override val onPlayerEvent: (Player, PlayerEvent) -> Unit,
) : Player {

    private enum class CastPlaybackState { NONE, STOPPED, BUFFERING, PLAYING, PAUSED }

    private var customData: JSONObject? = null
    private var podcast: Podcast? = null
    private var state: CastPlaybackState = CastPlaybackState.NONE
    private var remoteListenerAdded: Boolean = false
    private var registeredClient: RemoteMediaClient? = null
    private var localEpisodeUuid: String? = null
    private var remoteEpisodeUuid: String? = null
    private var playbackEffects: PlaybackEffects? = null
    private val remoteMediaClientListener = RemoteMediaClientListener()
    private val playPauseCallback = PlayPauseCallback(playbackStatsCollector, currentClient = { remoteMediaClient })

    private val sessionManager: SessionManager?
        get() = CastContext.getSharedInstance()?.sessionManager

    private val castSession: CastSession?
        get() = sessionManager?.currentCastSession

    private val remoteMediaClient: RemoteMediaClient?
        get() = castSession?.remoteMediaClient

    private val boundSession: CastSession? = castSession

    private val isMediaLoaded: Boolean
        get() = isConnected &&
            (remoteMediaClient?.hasMediaSession() ?: false) &&
            TextUtils.equals(localEpisodeUuid, remoteEpisodeUuid) &&
            state != CastPlaybackState.NONE &&
            state != CastPlaybackState.STOPPED

    private var episodeLocation: EpisodeLocation? = null

    private val episode get() = episodeLocation?.episode

    override val url: String?
        get() = (episodeLocation as? EpisodeLocation.Stream)?.uri

    override val isRemote: Boolean
        get() = true

    override val isStreaming: Boolean
        get() = true

    override val name: String
        get() = "Cast"

    override var isDownloading: Boolean = false

    override val episodeUuid: String?
        // READ UNDER THE SAME LOCK `setEpisode` WRITES UNDER. This is the property the bound seek decides
        // on, and a plain field read could observe it mid-change.
        get() = currentEpisodeUuidLocked()

    override val filePath: String? = null

    private val isConnected: Boolean
        get() {
            val castSession = CastContext.getSharedInstance()?.sessionManager?.currentCastSession
            return castSession != null && castSession.isConnected
        }

    init {
        if (remoteMediaClient != null) {
            addRemoteMediaListener()
            setMetadataFromRemote()
        }
    }

    suspend fun isBoundToCurrentSession(): Boolean {
        return withContext(Dispatchers.Main) {
            boundSession != null && boundSession === castSession
        }
    }

    fun updateFromRemoteIfRequired() {
        if (remoteEpisodeUuid != null) {
            updatePlaybackState()
        }
    }

    override suspend fun isPlaying(): Boolean {
        return withContext(Dispatchers.Main) {
            isMediaLoaded && (remoteMediaClient?.isPlaying ?: false)
        }
    }

    override suspend fun bufferedUpToMs(): Int {
        return 0
    }

    override suspend fun bufferedPercentage(): Int {
        return 0
    }

    override suspend fun durationMs(): Int? {
        return episode?.durationMs
    }

    override suspend fun isBuffering(): Boolean {
        return state == CastPlaybackState.BUFFERING
    }

    override suspend fun getCurrentPositionMs(): Int {
        return withContext(Dispatchers.Main) {
            if (!isMediaLoaded) {
                return@withContext -1
            }

            val streamPositionMs = remoteMediaClient?.approximateStreamPosition?.toInt() ?: 0
            if (streamPositionMs <= 0) {
                return@withContext -1
            }

            updateMissingDuration()
            return@withContext streamPositionMs
        }
    }

    override suspend fun load(currentPositionMs: Int) {
    }

    override suspend fun play(currentPositionMs: Int) {
        withContext(Dispatchers.Main) {
            episode?.let {
                state = CastPlaybackState.BUFFERING
                loadEpisode(it.uuid, currentPositionMs, true, prefetchCastUrlIfLoadNeeded(it.uuid))
            }
        }
    }

    override suspend fun pause() {
        withContext(Dispatchers.Main) {
            if (isMediaLoaded) {
                remoteMediaClient?.pause()
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.Main) {
            state = CastPlaybackState.STOPPED
            remoteListenerAdded = false
            val client = registeredClient ?: remoteMediaClient
            client?.unregisterCallback(remoteMediaClientListener)
            client?.unregisterCallback(playPauseCallback)
            registeredClient = null
            playbackStatsCollector.onStop()
        }
    }

    override fun supportsTrimSilence(): Boolean {
        return false
    }

    override fun supportsVolumeBoost(): Boolean {
        return false
    }

    override fun supportsVideo(): Boolean {
        return true
    }

    override val enforcesEpisodeBoundSeek: Boolean get() = true

    // Upstream 8.26's signed-URL fetch, hoisted out of the seek's critical section:
    // a suspension point inside `synchronized` is a compile error, and the fetch is
    // the only suspension loadEpisode needs. Null means "not a UserEpisode" or the
    // fetch failed; loadEpisode reports the failure through its own error paths.
    // Outcome of the pre-lock signed-URL fetch. Carrying the failure (not collapsing it to
    // null) keeps the load-time error message able to name the cause.
    private sealed interface SignedUrlFetch {
        data class Url(val url: String) : SignedUrlFetch
        data class Failed(val cause: Exception) : SignedUrlFetch
    }

    private suspend fun prefetchCastUrl(episodeUuid: String): SignedUrlFetch? {
        val ep = episode
        if (ep !is UserEpisode || ep.uuid != episodeUuid) return null
        if (ep.serverStatus != UserEpisodeServerStatus.UPLOADED) return null
        return try {
            SignedUrlFetch.Url(withContext(Dispatchers.IO) { userEpisodeManager.getSignedPlaybackUrl(ep) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SignedUrlFetch.Failed(e)
        }
    }

    // Fetch ONLY when a load is actually needed: if the episode is already loaded on the
    // receiver, loadEpisode just resumes it and the fetched URL would be thrown away.
    private suspend fun prefetchCastUrlIfLoadNeeded(episodeUuid: String): SignedUrlFetch? =
        if (episodeUuid != remoteEpisodeUuid) prefetchCastUrl(episodeUuid) else null

    override suspend fun seekToTimeMsIfEpisode(positionMs: Int, expectedEpisodeUuid: String): Player.EpisodeSeekOutcome {
        // THE SAME CONTRACT AS LocalPlayer, enforced here because a cast player can be RE-POINTED by
        // `setEpisode` while a seek is in flight.
        //
        // TWO PHASES, AND THE SPLIT IS THE POINT:
        //   UNDER THE LOCK -- validate, take the pre-action position, and ISSUE the request. A re-pointing
        //     waits for this; nothing here suspends.
        //   AFTER RELEASE -- WAIT for the receiver's result. The wait suspends, which a monitor cannot
        //     hold, and by then the request has been issued against the episode that was validated.
        // Fetch BEFORE the lock: loadEpisode must not suspend inside `synchronized`. Only when
        // a load is actually pending -- if the episode is already on the receiver the seek
        // resumes it and the URL would be wasted.
        val prefetchedUrl = prefetchCastUrlIfLoadNeeded(expectedEpisodeUuid)
        val issued = withContext(Dispatchers.Main) {
            synchronized(episodeLock) {
                if (localEpisodeUuid != expectedEpisodeUuid) {
                    Timber.i("CastPlayer refused a seek: episode changed")
                    return@synchronized Issued.Refused
                }
                // THE RECEIVER'S OWN EPISODE MUST MATCH before its position can be called this
                // operation's pre-action value: `approximateStreamPosition` describes what the RECEIVER
                // plays (`remoteEpisodeUuid`), not what this client intends (`localEpisodeUuid`). During a
                // load they differ, so an unvalidated read would report the OLD recording's position as
                // the provenance of an operation on the new one.
                //
                // AN UNAVAILABLE POSITION IS NOT A REFUSAL. A successful load has no pre-action position
                // on the receiver yet; the position is ABSENT while the execution is still ACCEPTED.
                val before = remoteMediaClient?.approximateStreamPosition
                    ?.takeIf { remoteEpisodeUuid != null && TextUtils.equals(remoteEpisodeUuid, expectedEpisodeUuid) }
                if (isMediaLoaded) {
                    val client = remoteMediaClient ?: return@synchronized Issued.Refused
                    val seekOptions = MediaSeekOptions.Builder()
                        .setPosition(positionMs.toLong())
                        .setCustomData(customData)
                        .setResumeState(MediaSeekOptions.RESUME_STATE_UNCHANGED)
                        .build()
                    // THE SEEK'S RESULT IS RETAINED AND AWAITED TOO. Discarding it and reporting accepted
                    // immediately was the very defect I had just fixed for the load, left in place for the
                    // seek: the caller would see acceptance BEFORE the receiver had acted, and with no
                    // pre-action position. ISSUED IS NOT COMPLETED, for either request.
                    //  is declared non-null on this SDK: the request is always issued once a client
                    // exists, and any receiver-level failure arrives through the callback below.
                    val pending = client.seek(seekOptions)
                    Issued.Pending(pending = pending, positionMs = before)
                } else {
                    val local = localEpisodeUuid ?: return@synchronized Issued.Refused
                    // THE LOAD IS ISSUED UNDER THIS BOUNDARY; its PendingResult is carried out so the
                    // check and the issue stay one step while the WAIT happens after release. A null
                    // PendingResult means no receiver took the request -- a refusal, not silent success.
                    loadEpisode(local, positionMs, true, prefetchedUrl)
                        ?.let { Issued.Pending(pending = it, positionMs = before) }
                        ?: Issued.Refused
                }
            }
        }
        return when (issued) {
            Issued.Refused -> Player.EpisodeSeekOutcome.Refused

            is Issued.Pending -> {
                // ISSUED IS NOT COMPLETED. Only the receiver's callback says whether it performed the
                // request, so the outcome comes from there rather than from the send.
                val outcome = awaitCastResult(issued.pending)
                if (outcome == CastRemoteOutcome.Accepted) addRemoteMediaListener()
                // ACCEPTED ONLY WHEN THE RECEIVER SAID SO. A timeout or lost outcome is UNKNOWN, and it
                // must not read as either success or a refusal a caller could retry into a repeat.
                Player.EpisodeSeekOutcome(
                    accepted = outcome == CastRemoteOutcome.Accepted,
                    positionMs = issued.positionMs,
                    unknown = outcome == CastRemoteOutcome.Unknown,
                )
            }
        }
    }

    /** What a cast request under the exclusion boundary produced. */
    private sealed interface Issued {
        /** The binding was refused, or no receiver took the request. */
        data object Refused : Issued

        /** A load was issued, with its pending result and the pre-action position it was issued with. */
        data class Pending(
            val pending: com.google.android.gms.common.api.PendingResult<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>,
            val positionMs: Long?,
        ) : Issued
    }

    override suspend fun seekToTimeMs(positionMs: Int) {
        withContext(Dispatchers.Main) {
            if (isMediaLoaded) {
                val seekOptions = MediaSeekOptions.Builder()
                    .setPosition(positionMs.toLong())
                    .setCustomData(customData)
                    .setResumeState(MediaSeekOptions.RESUME_STATE_UNCHANGED)
                    .build()
                remoteMediaClient?.seek(seekOptions)
            } else {
                localEpisodeUuid?.let { uuid ->
                    loadEpisode(uuid, positionMs, true, prefetchCastUrlIfLoadNeeded(uuid))
                }
            }
        }
    }

    override suspend fun setPlaybackEffects(playbackEffects: PlaybackEffects) {
        withContext(Dispatchers.Main) {
            this@CastPlayer.playbackEffects = playbackEffects
            setPlayerEffects()
        }
    }

    private fun setPlayerEffects() {
        if (playbackEffects == null) {
            return
        }
        remoteMediaClient?.setPlaybackRate(calcPlaybackSpeed())
    }

    private fun calcPlaybackSpeed(): Double {
        val playbackEffects: PlaybackEffects =
            playbackEffects ?: return 1.0
        // check we are in the limits
        var speed = playbackEffects.playbackSpeed
        if (speed > MediaLoadOptions.PLAYBACK_RATE_MAX) {
            speed = MediaLoadOptions.PLAYBACK_RATE_MAX
        } else if (speed < MediaLoadOptions.PLAYBACK_RATE_MIN) {
            speed = MediaLoadOptions.PLAYBACK_RATE_MIN
        }
        return speed
    }

    override fun setVolume(volume: Float) {
    }

    override fun setPodcast(podcast: Podcast?) {
        this.podcast = podcast
    }

    // Guards the episode fields against the bound seek's read.
    //
    // The seek's episode validation reads these fields under this lock, and the re-pointing in
    // `loadEpisode` writes `localEpisodeUuid` under it too, so a seek's check cannot interleave
    // with a re-point. Note the seek issues its request under the lock but awaits the receiver's
    // result after release.
    //
    // A plain monitor rather than `Dispatchers.Main` because a lock cannot span a suspension, and the
    // seek needs to read these fields at a point where it cannot suspend.
    private val episodeLock = Any()

    override fun setEpisode(episode: BaseEpisode, preferStream: Boolean) {
        val prepared = EpisodeLocation.Stream(episode, episode.streamUrl, episode.isStreamUrlHls)
        val uuid = episode.uuid
        // THE WRITE IS COMPLETE WHEN THIS RETURNS, so a caller relying on the new episode sees it.
        synchronized(episodeLock) {
            this.episodeLocation = prepared
            localEpisodeUuid = uuid
            buildCustomData()
        }
    }

    /** The episode this player currently addresses, read without suspending. */
    private fun currentEpisodeUuidLocked(): String? = synchronized(episodeLock) { localEpisodeUuid }

    private fun addRemoteMediaListener() {
        if (remoteListenerAdded) {
            return
        }
        remoteListenerAdded = true
        registeredClient = remoteMediaClient
        registeredClient?.registerCallback(remoteMediaClientListener)
        registeredClient?.registerCallback(playPauseCallback)
    }

<<<<<<< HEAD
    // Waits for a cast request's RESULT, reporting whether the receiver ACCEPTED it.
    //
    // ISSUED IS NOT COMPLETED. `load`/`seek` returning a pending result means the request was SENT; only
    // the callback says what the receiver did with it. Reporting success at the send would claim a load or
    // seek that the receiver refused -- the same "counting a non-event as delivered" defect as the void
    // `loadEpisode` and the unawaited seek before it.
    //
    // A request that never completes would hang the caller, so the wait is bounded: a timeout is
    // UNAVAILABLE, not success.
    private suspend fun awaitCastResult(
        pending: com.google.android.gms.common.api.PendingResult<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>,
    ): CastRemoteOutcome = kotlinx.coroutines.withTimeoutOrNull(CAST_RESULT_TIMEOUT_MS) {
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            pending.setResultCallback { result ->
                // The result carries a Status; its success means the RECEIVER performed the request.
                val outcome = runCatching {
                    if (result.status.isSuccess) CastRemoteOutcome.Accepted else CastRemoteOutcome.Refused
                }.getOrDefault(CastRemoteOutcome.Unknown)
                if (continuation.isActive) continuation.resumeWith(Result.success(outcome))
            }
        }
    } ?: CastRemoteOutcome.Unknown

    // WHAT THE RECEIVER DID WITH AN ISSUED REQUEST.
    //
    // Unknown IS NOT Refused. A refusal is something the RECEIVER DECIDED, and a caller may act on it; a
    // TIMEOUT or a lost outcome means WE DO NOT KNOW whether the request ran, and reporting that as a
    // refusal would invite a retry that could REPEAT an operation the receiver already performed. Unknown
    // execution stays unknown through every caller rather than becoming a retryable-looking failure.
    private enum class CastRemoteOutcome { Accepted, Refused, Unknown }

    // Issues a cast load, reporting whether one was actually ISSUED.
    //
    // IT RETURNS A RESULT BECAUSE ITS ABSENCE WAS BEING READ AS SUCCESS. Every early `return` here is a
    // refusal -- no episode, no podcast, no URL, an unsupported local file, no receiver -- and a caller
    // that treats "returned" as "loaded" reports a load that never happened. That is the same
    // "counting a non-event as delivered" defect as the unawaited seek.
    // NON-SUSPENDING so it can issue under the caller's lock. Upstream 8.26 fetches
    // the signed URL inside this function; ours hoists that suspension into
    // prefetchCastUrl, called before the critical section, and the result is passed in.
    private fun loadEpisode(
        episodeUuid: String,
        currentPositionMs: Int,
        autoPlay: Boolean,
        signedUrl: SignedUrlFetch?,
    ): com.google.android.gms.common.api.PendingResult<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>? {
=======
    private suspend fun loadEpisode(episodeUuid: String, currentPositionMs: Int, autoPlay: Boolean) {
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
        if (episodeUuid == remoteEpisodeUuid && autoPlay) {
            val client = remoteMediaClient ?: return null
            // `play()` here is a resume on the receiver, issued -- the caller awaits nothing because this
            // branch performs no LOAD; the listener is already attached.
            client.play()
            return null
        }
        synchronized(episodeLock) {
            localEpisodeUuid = episodeUuid
        }
        val episode = episode
        val podcast = podcast
        if (episode == null || podcast == null || episodeUuid != episode.uuid) {
            return null
        }
        val url = episodeLocation?.uri ?: return null
        if (episode is UserEpisode && (episode.serverStatus != UserEpisodeServerStatus.UPLOADED || episode.downloadUrl == null)) {
            onPlayerEvent(this, PlayerEvent.PlayerError("Unable to cast local file"))
            return null
        }
        // A cast device fetches the file itself and cannot send our auth header, so it needs a signed URL.
<<<<<<< HEAD
        // The fetch itself happened in prefetchCastUrl, outside the caller's critical section.
        val castUrl = if (episode is UserEpisode) {
            when (val fetch = signedUrl) {
                is SignedUrlFetch.Url -> fetch.url
                is SignedUrlFetch.Failed -> {
                    // A signed URL is a credential: the cause's message can carry the request
                    // URL, so the USER-VISIBLE error is produced by [Companion.cloudLoadErrorMessage]
                    // (class name only) and the details go to the log URL-scrubbed.
                    // No throwable argument: Timber would append the stack trace whose
                    // first line is the cause's unscrubbed message (the signed URL).
                    Timber.e("Signed-URL fetch failed for %s: %s: %s", episodeUuid, fetch.cause.javaClass.simpleName, scrubCredential(fetch.cause.message))
                    onPlayerEvent(this, PlayerEvent.PlayerError(cloudLoadErrorMessage(fetch.cause)))
                    return null
                }
                null -> {
                    onPlayerEvent(this, PlayerEvent.PlayerError("Could not load cloud file"))
                    return null
                }
=======
        val castUrl = if (episode is UserEpisode) {
            try {
                withContext(Dispatchers.IO) { userEpisodeManager.getSignedPlaybackUrl(episode) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onPlayerEvent(this, PlayerEvent.PlayerError("Could not load cloud file ${e.message}"))
                return
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
            }
        } else {
            url
        }
        val mediaInfo = buildMediaInfo(castUrl, episode, podcast)
        val loadOptions = MediaLoadOptions.Builder()
            .setAutoplay(autoPlay)
            .setPlaybackRate(calcPlaybackSpeed())
            .setPlayPosition(currentPositionMs.toLong())
            .setCustomData(customData)
            .build()
        // ISSUED, NOT AWAITED, because this runs INSIDE the caller's exclusion boundary and waiting there
        // would be a suspension inside a monitor. The PendingResult is returned so the caller awaits it
        // AFTER releasing the lock: the check and the ISSUE stay one step, and the wait happens outside.
        // A null here means no receiver accepted the request -- a refusal, not a silent success.
        return remoteMediaClient?.load(mediaInfo, loadOptions)
    }

    private fun buildMediaInfo(url: String, episode: BaseEpisode, podcast: Podcast): MediaInfo {
        val mediaMetadata = MediaMetadata(if (episode.isVideo) MediaMetadata.MEDIA_TYPE_MOVIE else MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            putString(MediaMetadata.KEY_TITLE, episode.title)
            putString(MediaMetadata.KEY_SUBTITLE, podcast.title)
            putString(MediaMetadata.KEY_ALBUM_ARTIST, podcast.author)
            putString(MediaMetadata.KEY_ALBUM_TITLE, podcast.title)
            addImage(WebImage(Uri.parse(podcast.getArtworkUrl(960))))
        }
        // STREAM_TYPE_BUFFERED is correct for VOD podcasts (including VOD HLS). Live HLS would
        // need STREAM_TYPE_LIVE, but we don't currently serve live streams.
        var mediaInfo = MediaInfo.Builder(url).setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).setMetadata(mediaMetadata)
        val contentType = if (episodeLocation.isHlsStream) {
            MimeTypes.APPLICATION_M3U8
        } else {
            episode.fileType
        }
        contentType?.let {
            mediaInfo = mediaInfo.setContentType(it)
        }
        customData?.let {
            mediaInfo = mediaInfo.setCustomData(it)
        }
        return mediaInfo.build()
    }

    private fun buildCustomData() {
        customData = JSONObject().apply {
            try {
                put(CUSTOM_DATA_EPISODE_UUID, episode?.uuid)
            } catch (e: JSONException) {
                Timber.e(e)
            }
        }
    }

    private fun setMetadataFromRemote() {
        Timber.d("Cast remote metadata available $remoteMediaClient")
        val remoteMediaClient = remoteMediaClient ?: return
        // Sync: We get the customData from the remote media information and update the local metadata if it happens to be different from the one we are currently using.
        // This can happen when the app was either restarted/disconnected + connected, or if the app joins an existing session while the Chromecast was playing a queue.
        remoteEpisodeUuid = getRemoteEpisodeUuid(remoteMediaClient)
    }

    private fun getRemoteEpisodeUuid(remoteMediaClient: RemoteMediaClient): String? {
        try {
            val mediaInfo = remoteMediaClient.mediaInfo ?: return null
            val customData = mediaInfo.customData
            if (customData != null && customData.has(CUSTOM_DATA_EPISODE_UUID)) {
                return customData.getString(CUSTOM_DATA_EPISODE_UUID)
            }
        } catch (e: JSONException) {
            Timber.e(e, "Exception processing update metadata")
        }

        return null
    }

    @OptIn(UnstableApi::class)
    private fun updatePlaybackState() {
        val remoteMediaClient = remoteMediaClient
        if (remoteMediaClient == null) {
            onPlayerEvent(this, PlayerEvent.PlayerPaused)
            return
        }

        val status = remoteMediaClient.playerState
        val idleReason = remoteMediaClient.idleReason
        val remoteEpisodeUuid = getRemoteEpisodeUuid(remoteMediaClient)

        if (localEpisodeUuid == null && remoteEpisodeUuid != null) {
            Timber.d("Remote has episode while local player is null. Remote: $remoteEpisodeUuid")
            onPlayerEvent(this, PlayerEvent.RemoteMetadataNotMatched(remoteEpisodeUuid))
            return
        }

        // Convert the remote playback states to media playback states.
        when (status) {
            MediaStatus.PLAYER_STATE_IDLE -> when (idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> onPlayerEvent(this, PlayerEvent.Completion(episodeUuid))

                MediaStatus.IDLE_REASON_ERROR -> {
                    Timber.e("Cast player error for episode $episodeUuid")
                    val error = PlaybackException("Cast playback error", null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
                    onPlayerEvent(this, PlayerEvent.PlayerError("Cast playback error", error))
                }

                MediaStatus.IDLE_REASON_CANCELED -> onPlayerEvent(this, PlayerEvent.PlayerPaused)

                MediaStatus.IDLE_REASON_INTERRUPTED -> Timber.i("Cast playback interrupted for episode $episodeUuid")

                else -> Timber.w("Unknown Cast idle reason $idleReason for episode $episodeUuid")
            }

            MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> {
                state = CastPlaybackState.BUFFERING
                onPlayerEvent(this, PlayerEvent.BufferingStateChanged)
            }

            MediaStatus.PLAYER_STATE_PLAYING -> {
                state = CastPlaybackState.PLAYING
                setMetadataFromRemote()
                onPlayerEvent(this, PlayerEvent.PlayerPlaying)
            }

            MediaStatus.PLAYER_STATE_PAUSED -> {
                state = CastPlaybackState.PAUSED
                setMetadataFromRemote()
                onPlayerEvent(this, PlayerEvent.PlayerPaused)
            }

            else -> {
                Timber.w("Unknown Cast event $status")
            }
        }

        // the MediaStatus of PLAYER_STATE_BUFFERING only reports when the media is buffering and not when it has stopped
        if (status != MediaStatus.PLAYER_STATE_BUFFERING) {
            onPlayerEvent(this, PlayerEvent.BufferingStateChanged)
        }
    }

    private fun updateMissingDuration() {
        if ((episode?.durationMs ?: 0) > 0) {
            return
        }
        val duration = if (!isMediaLoaded) 0 else (remoteMediaClient?.streamDuration?.toInt() ?: 0)
        if (duration > 0) {
            onPlayerEvent(this, PlayerEvent.DurationAvailable)
            episode?.durationMs = duration
        }
    }

    private inner class RemoteMediaClientListener : RemoteMediaClient.Callback() {
        override fun onMetadataUpdated() {
            Timber.d("Remote meta data updated")
            setMetadataFromRemote()
            if (localEpisodeUuid == null) {
                updatePlaybackState()
            }
        }

        override fun onStatusUpdated() {
            updatePlaybackState()
        }

        override fun onSendingRemoteMediaRequest() {}

        override fun onAdBreakStatusUpdated() {}

        override fun onQueueStatusUpdated() {}

        override fun onPreloadStatusUpdated() {}
    }

    companion object {
        private const val CUSTOM_DATA_EPISODE_UUID = "EPISODE_UUID"

        /** How long to wait for a receiver to report a cast request's outcome. */
        private const val CAST_RESULT_TIMEOUT_MS = 5_000L

        /** The user-visible failure text for a failed signed-URL fetch: the cause's class
         *  name only, never its message -- a signed URL is a credential. */
        internal fun cloudLoadErrorMessage(cause: Exception): String =
            "Could not load cloud file (${cause.javaClass.simpleName})"

        /** Strips URL-shaped substrings (credentials live in signed-URL query strings). */
        internal fun scrubCredential(message: String?): String? =
            message?.replace(Regex("https?://\\S+"), "<url>")
    }
}

private class PlayPauseCallback(
    private val statsCollector: PlaybackStatsCollector,
    private val currentClient: () -> RemoteMediaClient?,
) : RemoteMediaClient.Callback() {
    override fun onStatusUpdated() {
        val playerState = currentClient()?.playerState ?: return
        if (playerState == MediaStatus.PLAYER_STATE_PLAYING) {
            statsCollector.onStart()
        } else {
            statsCollector.onStop()
        }
    }
}
