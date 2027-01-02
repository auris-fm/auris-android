package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The ASR model artifacts are hosted on the project's own R2 bucket behind
 * download.auris.fm: cloud uploaded byte-identical copies of the pinned upstream
 * revisions and re-hashed them on the wire, so the apps download from there
 * instead of the Hugging Face mirror. The pinned revisions and the LFS sha256
 * pins are unchanged.
 */
class AsrModelHostingUrlTest {

    @Test
    fun `sense voice downloads from the auris R2 host at the pinned revision`() {
        assertEquals(
            "https://download.auris.fm/asr/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/2365baeacb507f821a0c8120fcee3d484dba7a07",
            SenseVoiceBackend.modelBaseUrl(),
        )
    }

    @Test
    fun `canary flash downloads from the auris R2 host at the pinned revision`() {
        assertEquals(
            "https://download.auris.fm/asr/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/9077164e0d3dd1d5353743e89ceaa1d3a770838c",
            CanaryFlashBackend.modelBaseUrl(),
        )
    }
}
