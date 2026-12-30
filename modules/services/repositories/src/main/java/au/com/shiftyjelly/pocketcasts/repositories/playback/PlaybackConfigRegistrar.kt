package au.com.shiftyjelly.pocketcasts.repositories.playback

import android.media.AudioManager
import android.os.Handler
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Registers a playback-configuration listener with the platform's AudioManager.
 *
 * A seam, not a wrapper for its own sake: the playback-config callback is the routing
 * event the voice route monitor settles on, and seam injection keeps the registration
 * itself testable without touching AudioManager in a JVM test.
 */
interface PlaybackConfigRegistrar {
    fun register(callback: AudioManager.AudioPlaybackCallback)
    fun unregister(callback: AudioManager.AudioPlaybackCallback)
}

@Singleton
class AudioManagerPlaybackConfigRegistrar @Inject constructor(
    private val audioManager: AudioManager,
) : PlaybackConfigRegistrar {
    override fun register(callback: AudioManager.AudioPlaybackCallback) {
        audioManager.registerAudioPlaybackCallback(callback, null as Handler?)
    }

    override fun unregister(callback: AudioManager.AudioPlaybackCallback) {
        audioManager.unregisterAudioPlaybackCallback(callback)
    }
}
