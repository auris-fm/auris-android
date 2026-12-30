package au.com.shiftyjelly.pocketcasts.voicecontrol.audio

import java.io.File
import org.junit.Assert.fail
import org.junit.Test

/**
 * The monthly security audit's Android finding (core issue 337): unused code could save
 * microphone audio to the public Downloads folder. It is deleted; this test keeps it deleted by
 * failing as soon as any main-source file reaches for shared storage on the audio path.
 *
 * Cheap by design (a source scan, no Robolectric): the point is that the access cannot come back
 * unnoticed, not that a particular call shape is exercised. A restored copy is caught here because
 * it would call one of the APIs below, so no filename check is needed.
 */
class MicAudioStorageBoundaryTest {

    private val voiceMainSources: File =
        File("src/main/kotlin/au/com/shiftyjelly/pocketcasts/voicecontrol")

    /** APIs that reach storage the app does not own, and where a recording must never land. */
    private val forbidden = listOf(
        "getExternalStoragePublicDirectory",
        "getExternalStorageDirectory",
        // A raw path bypasses the Environment API entirely.
        "/storage/emulated/",
        // Bare names, not the qualified `Environment.DIRECTORY_…`: a static import would
        // otherwise slip past this list.
        "DIRECTORY_DOWNLOADS",
        "DIRECTORY_MUSIC",
        "DIRECTORY_RECORDINGS",
        "MediaStore.Audio",
        "MediaStore.Downloads",
        "ACTION_CREATE_DOCUMENT",
    )

    @Test
    fun `no voice source writes audio outside app-private storage`() {
        if (!voiceMainSources.isDirectory) {
            fail("expected to scan ${voiceMainSources.absolutePath}; run from the voice module")
        }
        val offenders = voiceMainSources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val text = file.readText()
                forbidden.filter { token -> token in text }.map { "${file.name}: $it" }
            }
            .toList()

        if (offenders.isNotEmpty()) {
            fail("microphone audio must never be written to shared storage, found: $offenders")
        }
    }
}
