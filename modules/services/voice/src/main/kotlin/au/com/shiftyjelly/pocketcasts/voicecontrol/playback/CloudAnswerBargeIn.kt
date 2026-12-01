package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

/**
 * The barge-in contract's client side (cloud-assistant.md > Interruption): genuine user speech
 * during a playing cloud answer stops that answer, whatever the utterance goes on to do.
 *
 * The engine asks at speech onset; the sink owns every decision — whether a cloud answer is
 * actually playing, which turn it belongs to, and how the interruption reaches the server (an
 * `interrupt` frame while the turn socket is live, a pending report on the next turn's
 * authentication frame once it has closed).
 */
interface CloudAnswerBargeIn {
    /**
     * Stops the currently playing cloud answer because the user started speaking.
     *
     * Returns true when an answer was playing and has been stopped (with the interruption
     * reported through whichever path the socket allowed); false when nothing was playing, so
     * the onset is not barge-in and the caller changes nothing.
     */
    suspend fun stopForSpeechOnset(): Boolean
}
