package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguageChooser
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Persists the language chosen in the intro's offer and starts its download
 * once — scheduling here, with the app visible; the next foreground skips
 * while the job is still pending, so the download is not restarted.
 */
@Singleton
class VoiceLanguageChooserImpl @Inject constructor(
    private val settings: Settings,
    private val controller: ModelDownloadController,
    @DownloadScope private val scope: CoroutineScope,
) : VoiceLanguageChooser {
    override fun choose(language: String) {
        settings.voiceLanguageOverride.set(language, updateModifiedAt = false)
        controller.onLanguageChosen()
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class VoiceLanguageChooserModule {
    @Binds
    @Singleton
    abstract fun bindVoiceLanguageChooser(impl: VoiceLanguageChooserImpl): VoiceLanguageChooser
}
