package au.com.shiftyjelly.pocketcasts.account.di

import android.content.Context
import au.com.shiftyjelly.pocketcasts.account.onboarding.setup.ClipPracticePlayer
import au.com.shiftyjelly.pocketcasts.account.onboarding.setup.SetupPracticePlayerFactory
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
object SetupPracticeModule {

    /** The practice step's player: the bundled clip, played directly, never the person's player. */
    @Provides
    fun provideSetupPracticePlayerFactory(
        @ApplicationContext context: Context,
    ): SetupPracticePlayerFactory = SetupPracticePlayerFactory { ClipPracticePlayer(context) }
}
