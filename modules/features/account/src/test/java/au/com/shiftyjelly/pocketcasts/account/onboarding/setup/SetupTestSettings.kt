package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.Context
import android.content.SharedPreferences
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RuntimeEnvironment

/** The settings setup's steps read and write, over a real (Robolectric) SharedPreferences. */
internal fun setupTestPrefs(name: String = "setup_test"): SharedPreferences = RuntimeEnvironment.getApplication().getSharedPreferences(name, Context.MODE_PRIVATE)

/**
 * A fresh Settings view over the same persisted prefs. Building a second one is what a restart
 * looks like to the flow.
 */
internal fun setupTestSettings(prefs: SharedPreferences): Settings = mock {
    on { onboardingSetupStep } doReturn UserSetting.StringPref("onboardingSetupStep", "", prefs)
    on { onboardingSetupDone } doReturn UserSetting.BoolPref("onboardingSetupDone", false, prefs)
    on { onboardingSetupOpeningPlayed } doReturn UserSetting.BoolPref("onboardingSetupOpeningPlayed", false, prefs)
    on { voiceControlUserDisabled } doReturn UserSetting.BoolPref("voiceControlUserDisabled", false, prefs)
    on { voiceLanguageOverride } doReturn UserSetting.StringPref("voiceLanguageOverride", "", prefs)
    on { hasCompletedOnboarding() } doAnswer { prefs.getBoolean("CompletedOnboardingKey", false) }
    on { setHasDoneInitialOnboarding() } doAnswer { prefs.edit().putBoolean("CompletedOnboardingKey", true).apply() }
    on { resetOnboardingForReplay() } doAnswer {
        prefs.edit().putBoolean("CompletedOnboardingKey", false).apply()
        prefs.edit().putBoolean("onboardingSetupDone", false).apply()
        prefs.edit().putString("onboardingSetupStep", "").apply()
        prefs.edit().putBoolean("onboardingSetupOpeningPlayed", false).apply()
    }
}
