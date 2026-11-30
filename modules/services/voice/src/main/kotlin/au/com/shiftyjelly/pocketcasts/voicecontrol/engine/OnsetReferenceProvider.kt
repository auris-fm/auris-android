package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

/**
 * The reference the barge-in onset gate judges against: the audio that has actually RENDERED,
 * with the observation's position for its window. Its own type so the dependency graph can tell
 * it apart from the submitted-playback provider the endpoint filter uses.
 */
fun interface OnsetReferenceProvider {
    fun reference(): PlaybackReference
}
