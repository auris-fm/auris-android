package au.com.shiftyjelly.pocketcasts.preferences

import au.com.shiftyjelly.pocketcasts.models.to.RefreshState
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import android.provider.Settings as AndroidSettings

@Config(manifest = Config.NONE, sdk = [35])
@RunWith(RobolectricTestRunner::class)
class SettingsImplTest {
    private val publicPrefs = FakeSharedPreferences()
    private val privatePrefs = FakeSharedPreferences()

    init {
        AndroidSettings.Secure.putString(
            RuntimeEnvironment.getApplication().contentResolver,
            AndroidSettings.Secure.ANDROID_ID,
            "8bytesid",
        )
    }

    private val moshi = Moshi.Builder()
        .add(
            Instant::class.java,
            object : JsonAdapter<Instant>() {
                override fun fromJson(reader: JsonReader): Instant = Instant.parse(reader.nextString())
                override fun toJson(writer: JsonWriter, value: Instant?) {
                    writer.value(value?.toString())
                }
            },
        )
        .build()

    private val settings = SettingsImpl(
        sharedPreferences = publicPrefs,
        privatePreferences = privatePrefs,
        context = RuntimeEnvironment.getApplication(),
        firebaseRemoteConfig = mock<FirebaseRemoteConfig>(),
        moshi = moshi,
    )

    @Test
    fun `analytics is off until the user turns it on`() {
        assertFalse(
            "the policy promises analytics only when the user turns it on, so a fresh install must not send events",
            settings.collectAnalytics.value,
        )
    }

    @Test
    fun `the analytics consent chosen before this release is reset once`() {
        // Someone turned analytics on under the old policy, where it was on by default and
        // consent was never asked. That stored value is not a decision under this policy.
        // The class-level instance already consumed the one-time reset on a fresh install,
        // so this test clears the flag to stand at the upgrade it is about.
        publicPrefs.edit().remove("AnalyticsConsentResetToOff").commit()
        settings.collectAnalytics.set(true, updateModifiedAt = false)

        settings.resetAnalyticsConsentOnce()

        assertFalse("the old stored value must not survive the reset", settings.collectAnalytics.value)
    }

    @Test
    fun `a stored consent from the old policy is never read back as on`() {
        // The upgrade case, and the one that matters for privacy: the old release stored
        // on-by-default consent, and the app is built with that value already in storage.
        // Every reader — the settings screen, the analytics tracker — takes the value from
        // the built setting, so the stored true must be gone by the time anyone can read it.
        // The prefs are shared across tests in this class, and the reset flag is set by the
        // class-level instance. A real upgrade has neither the flag nor a cleared value.
        publicPrefs.edit()
            .putBoolean("SendUsageStatsKey", true)
            .remove("SendUsageStatsKeyModifiedAt")
            .remove("AnalyticsConsentResetToOff")
            .commit()

        val upgraded = SettingsImpl(
            sharedPreferences = publicPrefs,
            privatePreferences = privatePrefs,
            context = RuntimeEnvironment.getApplication(),
            firebaseRemoteConfig = mock<FirebaseRemoteConfig>(),
            moshi = moshi,
        )

        assertFalse(
            "a value stored under the old policy must not be readable as consent",
            upgraded.collectAnalytics.value,
        )
        assertTrue(
            "the upgrade must consume the one-time reset, so it does not run again",
            publicPrefs.getBoolean("AnalyticsConsentResetToOff", false),
        )
    }

    @Test
    fun `the reset happens once, so a later choice survives`() {
        settings.resetAnalyticsConsentOnce()
        settings.collectAnalytics.set(true, updateModifiedAt = false)

        settings.resetAnalyticsConsentOnce()

        assertTrue(
            "after the one-time reset, the user's own choice must be respected",
            settings.collectAnalytics.value,
        )
    }

    @Test
    fun `clearUserPreferences removes user keys from both preferences`() {
        settings.hideNotificationOnPause.set(true, updateModifiedAt = true)
        publicPrefs.edit().putString("SomeOtherKey", "value").commit()
        privatePrefs.edit().putString("SomePrivateKey", "value").commit()

        settings.clearUserPreferences()

        assertFalse(publicPrefs.contains("hideNotificationOnPause"))
        assertFalse(publicPrefs.contains("hideNotificationOnPauseModifiedAt"))
        assertFalse(publicPrefs.contains("SomeOtherKey"))
        assertFalse(privatePrefs.contains("SomePrivateKey"))
    }

    @Test
    fun `clearUserPreferences keeps the analytics consent preferences`() {
        settings.collectAnalytics.set(false, updateModifiedAt = false)
        settings.sendCrashReports.set(false, updateModifiedAt = false)
        settings.linkCrashReportsToUser.set(true, updateModifiedAt = false)

        settings.clearUserPreferences()

        assertFalse(settings.collectAnalytics.value)
        assertFalse(settings.sendCrashReports.value)
        assertTrue(settings.linkCrashReportsToUser.value)
    }

    @Test
    fun `clearUserPreferences keeps the device level keys`() {
        publicPrefs.edit().putString(AccountConstants.ANON_ID_KEY, "anon").commit()
        publicPrefs.edit().putString(Settings.PREFERENCE_STORAGE_CHOICE, "choice").commit()
        publicPrefs.edit().putString(Settings.PREFERENCE_STORAGE_CHOICE_NAME, "name").commit()
        publicPrefs.edit().putString(Settings.PREFERENCE_STORAGE_CUSTOM_FOLDER, "folder").commit()
        settings.setMigratedVersionCode(42)

        settings.clearUserPreferences()

        assertTrue(publicPrefs.contains(AccountConstants.ANON_ID_KEY))
        assertTrue(publicPrefs.contains(Settings.PREFERENCE_STORAGE_CHOICE))
        assertTrue(publicPrefs.contains(Settings.PREFERENCE_STORAGE_CHOICE_NAME))
        assertTrue(publicPrefs.contains(Settings.PREFERENCE_STORAGE_CUSTOM_FOLDER))
        assertEquals(42, settings.getMigratedVersionCode())
    }

    @Test
    fun `clearUserPreferences resets the in-memory refresh state`() {
        settings.setRefreshState(RefreshState.Failed("boom"))
        assertTrue(settings.refreshStateFlow.value is RefreshState.Failed)

        settings.clearUserPreferences()

        assertTrue(settings.refreshStateFlow.value is RefreshState.Never)
    }

    @Test
    fun `clearUserPreferences keeps the processed sign out flag`() {
        settings.setFullySignedOut(false)

        settings.clearUserPreferences()

        assertFalse(settings.getFullySignedOut())
    }

    @Test
    fun `clearUserPreferences refreshes the in-memory setting values`() {
        settings.hideNotificationOnPause.set(true, updateModifiedAt = false)
        assertTrue(settings.hideNotificationOnPause.flow.value)

        settings.clearUserPreferences()

        assertFalse(settings.hideNotificationOnPause.flow.value)
    }
}
