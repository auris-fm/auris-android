package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The engine-owned per-speech identity (one failure per interrupt). The engine calls
 * [startSpeech] SYNCHRONOUSLY at every `SpeechStarted` — before and independent of
 * [CloudAnswerBargeIn], so a false onset, and an onset whose barge-in gate rejects, still
 * take their epoch — and freezes the returned value for that speech's utterance, carried on
 * the utterance's cloud turn. The sink calls [latestStarted] exactly once, at RENDER time,
 * to record the speech the failure landed in; it never re-reads identity at gate time.
 */
@Singleton
class SpeechEpochClock @Inject constructor() {
    private val counter = AtomicLong(0)

    /** Called by the engine at every `SpeechStarted`; returns the new speech's epoch. */
    fun startSpeech(): Long = counter.incrementAndGet()

    /** The latest speech that has started; read by the sink at render time. */
    fun latestStarted(): Long = counter.get()
}
