package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import javax.inject.Inject
import timber.log.Timber

/**
 * The same-speaker check's production counts (recognition-pipeline spec, "Production
 * wake-word analytics"): ONE count per checked follow-up, recorded at the engine's
 * read site (the check's deadline), and a drop count only when the read decision was
 * a different speaker. No score, no audio, no embeddings.
 */
interface SpeakerCheckAnalytics {
    fun recordSpeakerCheck(dropped: Boolean)
}

class TimberSpeakerCheckAnalytics @Inject constructor() : SpeakerCheckAnalytics {
    override fun recordSpeakerCheck(dropped: Boolean) {
        Timber.i("[SpeakerCheck] checked dropped=%b", dropped)
    }
}
