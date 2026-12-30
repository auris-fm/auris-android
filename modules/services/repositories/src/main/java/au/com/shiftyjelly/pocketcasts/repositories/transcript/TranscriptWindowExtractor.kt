package au.com.shiftyjelly.pocketcasts.repositories.transcript

import au.com.shiftyjelly.pocketcasts.models.db.dao.TranscriptDao
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.servers.podcast.TranscriptService
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton

data class TranscriptWindow(
    val passage: String,
    val location: Int,
    val referenceTimeSecs: Int,
)

@Singleton
@Suppress("UNUSED_PARAMETER")
class TranscriptWindowExtractor @Inject constructor(
    transcriptDao: TranscriptDao,
    transcriptService: TranscriptService,
    fingerprintTimingManager: Lazy<FingerprintTimingManager>,
    playbackManager: Lazy<PlaybackManager>,
) {
    // Smart bookmark enrichment read generated transcripts from Pocket Casts:
    // hard off in code, whatever the flags say.
    suspend fun extractWindow(episodeUuid: String, timeSecs: Int): TranscriptWindow? = null
}
