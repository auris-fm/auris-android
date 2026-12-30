package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext

/** A provider that never has a playback snapshot: the "nothing playing" case, for engine tests that do not exercise context. */
internal object EmptyPlaybackContextProvider : PlaybackContextProvider {
    override fun current(): PlaybackContext = PlaybackContext()
}
