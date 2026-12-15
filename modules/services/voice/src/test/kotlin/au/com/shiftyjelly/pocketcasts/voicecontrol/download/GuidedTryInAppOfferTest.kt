package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import java.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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
import org.robolectric.shadows.ShadowApplication

/**
 * The in-app offer (the "later in the app" cases had no offer at
 * all). Whenever the app is open (including on the next open after a
 * background finish without notification permission), and
 * [GuidedTryOffer.decide] says offer, the app shows the guided try in place.
 * Answering the offer spends it, so a re-emitted Ready cannot re-offer.
 */
@RunWith(RobolectricTestRunner::class)
class GuidedTryInAppOfferTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val controllerState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    private val controller: ModelDownloadController = mock {
        on { state }.doReturn(controllerState as StateFlow<ModelDownloadState>)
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
        settings = settings,
        context = context,
    )

    @Test
    fun `ready, intro finished, microphone granted offers in place and spends`() {
        controllerState.value = ModelDownloadState.Ready
        val inApp = offer()
        assertTrue(inApp.decide())
        // Deciding is side-effect free; the offer is spent at launch.
        assertEquals(0, offered.written.size)
        assertTrue(inApp.spend())
    }

    @Test
    fun `a download still running does not offer and does not spend`() {
        controllerState.value = ModelDownloadState.Downloading(progressPercent = 10)
        val inApp = offer()
        assertFalse(inApp.decide())
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `a spent offer does not offer again`() {
        controllerState.value = ModelDownloadState.Ready
        whenever(settings.onboardingGuidedTryOffered).thenReturn(FakeBoolSetting(true))
        val inApp = offer()
        assertFalse(inApp.decide())
    }

    @Test
    fun `a re-emitted Ready cannot re-offer`() {
        controllerState.value = ModelDownloadState.Ready
        val inApp = offer()
        assertTrue(inApp.decide())
        assertTrue(inApp.spend())
        // A second evaluation (the flow re-emits Ready on re-verification) sees
        // the offer already spent.
        assertFalse(inApp.decide())
        assertFalse(inApp.spend())
    }

    @Test
    fun `a still-running intro is not offered in place`() {
        controllerState.value = ModelDownloadState.Ready
        whenever(settings.hasCompletedOnboarding()).thenReturn(false)
        val inApp = offer()
        assertFalse(inApp.decide())
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `without the microphone it is not offered`() {
        controllerState.value = ModelDownloadState.Ready
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        val inApp = offer()
        assertFalse(inApp.decide())
        assertEquals(0, offered.written.size)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `deciding does not spend until the caller says it showed the try`() = kotlinx.coroutines.test.runTest {
        controllerState.value = ModelDownloadState.Ready
        val inApp = offer()
        val events = mutableListOf<Boolean>()
        backgroundScope.launch { inApp.offerReadyFlow().collect { events += it } }
        testScheduler.runCurrent()
        // The flow only REPORTS readiness; the offer is still unspent.
        assertEquals(listOf(true), events)
        assertEquals(0, offered.written.size)

        // Spending happens where the try is actually shown.
        assertTrue(inApp.spend())
        assertEquals(listOf(true), offered.written)

        // And a spent offer is never reported ready again.
        val again = mutableListOf<Boolean>()
        val job = launch { inApp.offerReadyFlow().collect { again += it } }
        testScheduler.runCurrent()
        assertEquals(listOf(false), again)
        assertEquals(listOf(true), offered.written)
        job.cancel()
    }

    private class FakeBoolSetting(private val initial: Boolean) : UserSetting<Boolean>(
        sharedPrefKey = "guided",
        sharedPrefs = mock(),
    ) {
        val written = mutableListOf<Boolean>()
        override fun get(): Boolean = written.lastOrNull() ?: initial
        override fun persist(value: Boolean, commit: Boolean) { written += value }
        override fun set(value: Boolean, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) {
            written += value
            // Mirror the base set: callers read the cached flow via value.
            _flow.value = get()
        }
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `ready with onboarding not yet completed does not offer until the flag flips`() = kotlinx.coroutines.test.runTest {
        val incompleteSettings: Settings = mock {
            on { hasCompletedOnboarding() }.doReturn(false)
            on { onboardingGuidedTryOffered }.doReturn(offered)
        }
        controllerState.value = ModelDownloadState.Ready
        val inApp = GuidedTryInAppOffer(
            modelDownloadController = controller,
            voiceLanguageSupport = languageSupport,
            settings = incompleteSettings,
            context = context,
        )
        val events = mutableListOf<Boolean>()
        backgroundScope.launch { inApp.offerReadyFlow().collect { events += it } }
        testScheduler.runCurrent()
        // The step-7 landing case: the collector starts with Ready and the flag
        // still false — no offer yet, the download state never re-emits.
        assertEquals(listOf(false), events)
        assertEquals(0, offered.written.size)

        inApp.markOnboardingCompleted()
        testScheduler.runCurrent()
        // Flipping the completed flag re-evaluates: reported ready once, still unspent.
        assertEquals(listOf(false, true), events)
        assertEquals(0, offered.written.size)

        inApp.markOnboardingCompleted()
        testScheduler.runCurrent()
        assertEquals(listOf(false, true), events)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `a flag completed elsewhere is picked up when collection restarts`() = kotlinx.coroutines.test.runTest {
        // The StoriesActivity ending: settings gets the flag, nothing calls mark.
        val flagSettings: Settings = mock {
            on { hasCompletedOnboarding() }.doReturn(false)
            on { onboardingGuidedTryOffered }.doReturn(offered)
        }
        controllerState.value = ModelDownloadState.Ready
        val inApp = GuidedTryInAppOffer(
            modelDownloadController = controller,
            voiceLanguageSupport = languageSupport,
            settings = flagSettings,
            context = context,
        )
        val first = mutableListOf<Boolean>()
        backgroundScope.launch { inApp.offerReadyFlow().collect { first += it } }
        testScheduler.runCurrent()
        // Collection started while the singleton's seed still said false: not ready yet.
        assertEquals(listOf(false), first)

        // The flag is set elsewhere (StoriesActivity calls setHasDoneInitialOnboarding).
        whenever(flagSettings.hasCompletedOnboarding()).doReturn(true)

        // A NEW collection (the app opening again) re-seeds from settings and reports ready.
        val second = mutableListOf<Boolean>()
        val job = launch { inApp.offerReadyFlow().collect { second += it } }
        testScheduler.runCurrent()
        assertEquals(listOf(true), second)
        job.cancel()

        // Spending at launch takes the one offer; nothing ready afterwards.
        assertTrue(inApp.spend())
        assertEquals(listOf(true), offered.written)
        assertEquals(listOf(true), second)
    }
}
