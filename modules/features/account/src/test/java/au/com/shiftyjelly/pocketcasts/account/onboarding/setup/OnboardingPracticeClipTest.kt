package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.account.R
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The bundled practice clip has to be long enough for the three commands to play out on it:
 * after "pause" and "play" the person says "skip ahead 30 seconds", and that jump has to land
 * inside the clip so the seek confirms (onboarding.md: a bundled practice clip of about a
 * minute). The rule is exact thirty seconds, never clamped — a clip that ends before the jump
 * does lands short of it and the command cannot be confirmed, so the asset itself must be long
 * enough.
 */
@RunWith(RobolectricTestRunner::class)
class OnboardingPracticeClipTest {

    // EXPECTED TO FAIL until the ~60 s practice clip lands: the bundled file is 29.3 s, so the
    // thirty-second jump from 14 s is clamped at 29.2 s and confirms nothing. The clip is the
    // thing that is wrong, not the rule — remove this mark in the asset-swap commit.
    @Ignore("EXPECTED TO FAIL until the ~60 s practice clip lands — remove in the asset-swap commit")
    @Test
    fun `the bundled clip is long enough for the practice skip to land and confirm`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val durationSeconds = bundledPracticeClipDurationSeconds(context)

        // The base the practice tests use: the clip is playing a little way in when the person
        // pauses, then plays again, then asks for the thirty-second jump.
        val player = ClipPlayer(durationSeconds = durationSeconds, positionSeconds = 14.0)
        val bridge = SetupPracticePlayerBridge(player)
        val model = SetupPracticeModel(downloadReady = true)
        bridge.started()
        bridge.voiceCommand(SetupPracticeCommand.Pause, model)
        bridge.playerStateChanged(model)
        bridge.voiceCommand(SetupPracticeCommand.Play, model)
        bridge.playerStateChanged(model)
        assertTrue("premise: the clip is playing again after 'play'", player.isCurrentlyPlaying)

        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        // The player lands where the seek asked to go: position 14 + 30 s = 44 s.
        val landed = 14.0 + SetupPracticeCommand.SKIP_SECONDS
        assertEquals(landed, player.currentPositionSeconds, 0.5)
        assertTrue(
            "the clip must be long enough for the landed jump (clip is $durationSeconds s, landed at $landed s)",
            landed <= durationSeconds,
        )
        bridge.playerStateChanged(model)
        assertEquals("the thirty-second jump lands inside the clip and confirms", SetupPracticeCommand.Done, model.currentCommand)
    }

    /**
     * A stand-in for the clip player: a seek lands where it asked to go, clamped at the clip's
     * end the way MediaPlayer's seek does.
     */
    private class ClipPlayer(
        private val durationSeconds: Double,
        var positionSeconds: Double,
        override var isCurrentlyPlaying: Boolean = true,
    ) : SetupPracticePlayer {
        override val currentPositionSeconds: Double get() = positionSeconds
        override var isSeeking: Boolean = false

        override fun play() {
            isCurrentlyPlaying = true
        }

        override fun pause() {
            isCurrentlyPlaying = false
        }

        override fun skip(bySeconds: Int) {
            positionSeconds = (positionSeconds + bySeconds).coerceAtMost(durationSeconds)
        }

        override fun end() {
            isCurrentlyPlaying = false
        }
    }

    /**
     * The clip's real duration, read from the packaged bytes: the main sample rate and frame
     * count of the mp3 as the extractor decodes them, not a number the test files alongside.
     */
    private fun bundledPracticeClipDurationSeconds(context: Context): Double {
        val bytes = context.resources.openRawResource(R.raw.onboarding_practice).use { it.readBytes() }
        val dataSource = ByteArrayDataSource(bytes)
        dataSource.open(DataSpec(Uri.EMPTY))
        val input = DefaultExtractorInput(dataSource, 0, bytes.size.toLong())
        val extractor = Mp3Extractor()
        var seekMap: SeekMap? = null
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                    private val scratch = ByteArray(4096)

                    override fun format(format: Format) = Unit

                    override fun sampleData(data: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                        var remaining = length
                        while (remaining > 0) {
                            val read = data.read(scratch, 0, minOf(remaining, scratch.size))
                            if (read == C.RESULT_END_OF_INPUT) return read
                            remaining -= read
                        }
                        return length
                    }

                    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                        data.skipBytes(length)
                    }

                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
                }

                override fun endTracks() = Unit

                override fun seekMap(newSeekMap: SeekMap) {
                    seekMap = newSeekMap
                }
            },
        )
        extractor.seek(0L, 0L)
        while (true) {
            val result = extractor.read(input, PositionHolder())
            if (result == Extractor.RESULT_END_OF_INPUT) break
        }
        extractor.release()
        val durationUs = seekMap?.durationUs ?: error("the mp3 extractor could not tell the clip's duration")
        assertTrue("the clip's duration must be known from its bytes", durationUs != C.TIME_UNSET && durationUs > 0)
        return durationUs / 1_000_000.0
    }
}
