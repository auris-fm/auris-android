package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import kotlin.coroutines.cancellation.CancellationException

/**
 * One job start's download work. After a system STOP (constraints changed,
 * the user stopped the job) the run must neither report failure nor finish:
 * a stop is not a failure, the shade stays empty, and the rescheduled run
 * redoes the work. `stopped` suppresses both [run]'s onFailed and finish —
 * including failures that arrive as a Result wrapping the cancellation —
 * and a CancellationException is rethrown, never turned into a failure.
 */
internal class DownloadJobWork<B>(
    private val stopped: () -> Boolean,
) {
    suspend fun run(
        selectBackend: suspend () -> B?, // null: language unsupported, nothing to download
        ensureAsr: suspend (B) -> Result<*>,
        ensureLfm: suspend () -> Result<*>,
        warmTranslation: suspend () -> Result<*>,
        onReady: () -> Unit,
        onFailed: (String) -> Unit,
        finish: (Boolean) -> Unit,
    ) {
        val finishJob = { reschedule: Boolean -> if (!stopped()) finish(reschedule) }
        val fail = { reason: String -> if (!stopped()) onFailed(reason) }
        try {
            val backend = selectBackend()
            if (backend == null) {
                // Unsupported language: nothing to download (the spec's launch rule).
                finishJob(false)
                return
            }
            val asr = ensureAsr(backend)
            if (asr.isFailure) {
                fail(asr.exceptionOrNull()?.message ?: "download failed")
                finishJob(true) // exponential backoff reruns the job
                return
            }
            val lfm = ensureLfm()
            if (lfm.isFailure) {
                fail(lfm.exceptionOrNull()?.message ?: "LFM download failed")
                finishJob(true)
                return
            }
            val warm = warmTranslation()
            if (warm.isFailure) {
                fail(warm.exceptionOrNull()?.message ?: "translation model failed")
                finishJob(true)
                return
            }
            // Ready only after every file is verified — the state the app may show, and
            // the one that removes the progress notification.
            onReady()
            finishJob(false)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            fail(t.message ?: t.javaClass.simpleName)
            finishJob(true)
        }
    }
}
