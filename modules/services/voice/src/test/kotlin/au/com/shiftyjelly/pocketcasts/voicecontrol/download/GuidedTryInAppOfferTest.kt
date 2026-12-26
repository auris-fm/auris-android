package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import java.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The in-app offer of the guided first try, evaluated AT PLAYBACK START (spec
 * onboarding.md, guided first try): the sheet is offered over the player only,
 * with a minute remaining, when voice can work. A start that cannot show the
 * sheet spends nothing; the offer is spent where the try is actually launched.
 */
@RunWith(RobolectricTestRunner::class)
class GuidedTryInAppOfferTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val controllerState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    private val controller: ModelDownloadController = mock {
        on { state }.doReturn(controllerState as StateFlow<ModelDownloadState>)
    }

    private val externalMicName = MutableStateFlow<String?>(null)
    private val externalMic: ExternalMicrophoneStatus = mock {
        on { name }.doReturn(externalMicName as StateFlow<String?>)
    }

    private val offered = FakeBoolSetting(false)
    private val settings: Settings = mock {
        on { hasCompletedOnboarding() }.doReturn(true)
        on { onboardingGuidedTryOffered }.doReturn(offered)
    }

    private val languageSupport: VoiceLanguageSupport = mock {
        on { isSupported() }.doReturn(true)
    }

    @Before
    fun setUp() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    }

    private fun offer() = GuidedTryInAppOffer(
        modelDownloadController = controller,
        voiceLanguageSupport = languageSupport,
        externalMicrophoneStatus = externalMic,
        settings = settings,
        context = context,
    )

    private fun ready() {
        controllerState.value = ModelDownloadState.Ready
        externalMicName.value = "Earbuds"
    }

    @Test
    fun `ready and the player on screen with a minute left offers and spends once`() {
        ready()
        val inApp = offer()
        // Deciding is side-effect free; the offer is spent at launch.
        assertTrue(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
        assertEquals(0, offered.written.size)
        assertTrue(inApp.spend())
        // A later start sees the offer already spent.
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
        assertFalse(inApp.spend())
    }

    @Test
    fun `a start with the player off screen waits and spends nothing`() {
        ready()
        val inApp = offer()
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = false, minuteRemaining = true))
        assertEquals(0, offered.written.size)
        // The offer is not spent: the next qualifying start can still offer.
        assertTrue(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
    }

    @Test
    fun `a start with less than a minute remaining waits and spends nothing`() {
        ready()
        val inApp = offer()
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = false))
        assertEquals(0, offered.written.size)
        assertTrue(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
    }

    @Test
    fun `without an external microphone it is not offered`() {
        controllerState.value = ModelDownloadState.Ready
        externalMicName.value = null
        val inApp = offer()
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `without the microphone permission it is not offered`() {
        ready()
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        val inApp = offer()
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `a download still running does not offer and does not spend`() {
        controllerState.value = ModelDownloadState.Downloading(progressPercent = 10)
        externalMicName.value = "Earbuds"
        val inApp = offer()
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `a still-running intro is not offered until onboarding completes`() {
        ready()
        whenever(settings.hasCompletedOnboarding()).doReturn(false)
        val inApp = offer()
        assertFalse(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
        assertEquals(0, offered.written.size)

        inApp.markOnboardingCompleted()
        assertTrue(inApp.decideAtPlaybackStart(playerOnScreen = true, minuteRemaining = true))
    }

    private class FakeBoolSetting(private val initial: Boolean) :
        UserSetting<Boolean>(
            sharedPrefKey = "guided",
            sharedPrefs = mock(),
        ) {
        val written = mutableListOf<Boolean>()
        private val myFlow = MutableStateFlow(initial)
        override fun get(): Boolean = written.lastOrNull() ?: initial
        override fun persist(value: Boolean, commit: Boolean) {
            written += value
        }
        override fun set(value: Boolean, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) {
            written += value
            // The base set refreshes the cached flow from get(); call it so
            // readers of `value` see the write.
            super.set(value, updateModifiedAt, commit, clock)
        }
    }
}
