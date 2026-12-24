package au.com.shiftyjelly.pocketcasts.repositories.playback

import android.content.Context
import android.media.AudioManager
import javax.inject.Inject

/**
 * Asks the platform where media output is currently routed (the device type, or null
 * when the platform answers none). A seam so the playback route report is testable
 * without a live AudioManager: the production implementation reads the platform, a test
 * substitutes its own answer.
 */
interface RoutedOutputQuery {
    fun routedOutputType(): Int?
}

class AudioManagerRoutedOutputQuery @Inject constructor(
    private val audioManager: AudioManager,
) : RoutedOutputQuery {
    override fun routedOutputType(): Int? {
        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .build()
        return audioManager.getAudioDevicesForAttributes(attributes).firstOrNull()?.type
    }
}

fun mediaRoutedOutputQuery(context: Context): AudioManagerRoutedOutputQuery = AudioManagerRoutedOutputQuery(
    context.getSystemService(Context.AUDIO_SERVICE) as AudioManager,
)
