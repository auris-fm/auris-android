package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.preferences.voice.OnboardingLaunchGate
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/** Backs [OnboardingLaunchGate] with the model download controller's schedule signal. */
@Singleton
class VoiceOnboardingLaunchGate @Inject constructor(
    private val controller: ModelDownloadController,
) : OnboardingLaunchGate {
    override suspend fun awaitScheduleAttempted() {
        controller.awaitScheduleAttempted()
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class VoiceOnboardingLaunchGateModule {
    @Binds
    @Singleton
    abstract fun bindOnboardingLaunchGate(impl: VoiceOnboardingLaunchGate): au.com.shiftyjelly.pocketcasts.preferences.voice.OnboardingLaunchGate
}
