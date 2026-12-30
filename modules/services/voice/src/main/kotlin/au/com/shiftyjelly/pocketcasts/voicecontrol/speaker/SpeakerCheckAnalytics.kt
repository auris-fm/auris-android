package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import javax.inject.Inject
import timber.log.Timber

/**
 * The same-speaker check's production counts (recognition-pipeline spec, "Production
 * wake-word analytics"): ONE count per STARTED check — counted by the controller the
 * moment its checked branch begins, before any embedding, so a check abandoned at the
 * deadline or whose verdict was never read still counts — and a drop count only for a
 * check the engine READ as a different speaker. No score, no audio, no embeddings.
 */
interface SpeakerCheckAnalytics {
    /** The controller calls this when a check starts (its checked branch begins). */
    fun checkStarted()

    /** The engine calls this only for a check it READ as a different speaker. */
    fun checkDropped()
}

class TimberSpeakerCheckAnalytics @Inject constructor() : SpeakerCheckAnalytics {
    override fun checkStarted() {
        Timber.i("[SpeakerCheck] started")
    }

    override fun checkDropped() {
        Timber.i("[SpeakerCheck] dropped (read: different speaker)")
    }
}
