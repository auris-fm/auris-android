package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Onboarding: Ready must not be reported before the translation model is installed — and it must
 * not be withheld just because the readiness cache has not finished loading yet. A gate read at
 * process start waits for that load instead of reading the conservative empty answer.
 */
class DiskVerifierTranslationLoadTest {

    /** The real load happens off the test dispatcher; this one is released by the test. */
    private class LoadingAvailability(
        vararg readyLanguages: String,
    ) : TranslationModelAvailability {
        private val ready = readyLanguages.toSet()
        val loaded = CompletableDeferred<Unit>()
        var reads = 0

        override fun isReady(sourceLanguage: String): Boolean {
            reads++
            // Before the load finishes the cache answers "not ready" — the conservative answer.
            return loaded.isCompleted && sourceLanguage.lowercase() in ready
        }

        override suspend fun awaitInitialLoad() {
            loaded.await()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `a verifier read before the load completes still finds an installed model`() = runTest {
        val availability = LoadingAvailability("zh")
        val verifier = DiskVerifier(
            modelsVerified = { true },
            sourceLanguage = { "zh" },
            translationAvailability = availability,
        )
        var answer: Boolean? = null
        val read = launch { answer = verifier() }
        runCurrent()
        // The read is parked on the initial load, not answered from the pre-load cache.
        assertTrue("the gate waits for the load", availability.reads == 0)

        availability.loaded.complete(Unit)
        read.join()
        assertTrue("Ready once the load has finished", answer == true)
    }
}
