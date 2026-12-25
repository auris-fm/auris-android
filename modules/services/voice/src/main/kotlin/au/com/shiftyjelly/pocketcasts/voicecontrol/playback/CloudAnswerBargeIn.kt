package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import java.util.UUID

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
    suspend fun stopForSpeechOnset(captureId: UUID?): Boolean

    /**
     * CLAIMS the handed-over hold for a cloud dispatch, synchronously at the dispatch entry
     * (voice-intents.md, "A barge-in takes over the hold"): from this moment the dispatch owns
     * the hold, so a release for the retained capture that arrives while the dispatch is still
     * in flight cannot hand the player back mid-answer. Returns true when a waiting handover
     * was claimed. A dispatch that fails before its commitment releases the hold it claimed.
     */
    suspend fun claimHandedOverHold(captureId: UUID?): Boolean

    /**
     * Releases a handed-over hold when the CAPTURE whose dispatch claimed it ends WITHOUT that
     * dispatch having registered a turn (prepare refused, claim refused, superseded): the engine
     * calls this when that capture's invocation finalizes. A registered turn has made the claim
     * its own, so this is a no-op then; every refusal, wherever it happens, gives the player
     * back. A no-op when nothing is claimed for this capture.
     */
    suspend fun releaseUnclaimedHandover(captureId: UUID?)

    /**
     * Releases a hold handed over by a barge-in, bound to the retained capture: the coordinator
     * calls this once at that capture's end, whatever its outcome. A claimed dispatch owns the
     * hold, so this is a no-op for it — the dispatch releases on a pre-commitment failure and a
     * committed turn releases under its own exit rules. A no-op when no handed-over hold exists.
     */
    suspend fun releaseHandedOverHold(captureId: UUID?)
}
