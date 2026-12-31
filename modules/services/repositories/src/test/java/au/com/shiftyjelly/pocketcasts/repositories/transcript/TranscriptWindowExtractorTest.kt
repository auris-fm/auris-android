package au.com.shiftyjelly.pocketcasts.repositories.transcript

import au.com.shiftyjelly.pocketcasts.models.db.dao.TranscriptDao
import au.com.shiftyjelly.pocketcasts.models.entity.Transcript
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.servers.podcast.TranscriptService
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

class TranscriptWindowExtractorTest {

    private val transcriptDao = mock<TranscriptDao> {
        on { observeTranscripts(any()) } doReturn
            kotlinx.coroutines.flow.flowOf(
                listOf(Transcript(episodeUuid = "episode-id", url = "url.vtt", type = "text/vtt", isGenerated = true)),
            )
    }
    private val transcriptService = mock<TranscriptService>()
    private val fingerprintTimingManager = mock<FingerprintTimingManager>()
    private val playbackManager = mock<PlaybackManager>()

    private val extractor = TranscriptWindowExtractor(
        transcriptDao = transcriptDao,
        transcriptService = transcriptService,
        fingerprintTimingManager = { fingerprintTimingManager },
        playbackManager = { playbackManager },
    )

    @Test
    fun `extract window is a hard off and reads nothing`() = runTest {
        assertNull(extractor.extractWindow("episode-id", timeSecs = 30))
        verifyNoInteractions(transcriptDao, transcriptService, fingerprintTimingManager, playbackManager)
    }
}
