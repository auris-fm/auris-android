package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import java.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * Drives the guided first try's screen (spec onboarding.md): it shows the
 * phrase, waits until earbuds or a headset are connected, listens, and
 * confirms when the phrase's pause actually runs. It can be dismissed and is
 * offered once — the offer is spent on dismiss and on confirmation alike.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GuidedTryViewModelTest {

    private class FakeRouteMonitor(initial: AudioRoute) : AudioRouteMonitor {
        override val route = MutableStateFlow(initial)
        override val availability = MutableStateFlow(AudioRoute.Unknown)
    }

    private class FakeBoolSetting(initial: Boolean) : UserSetting<Boolean>(
        sharedPrefKey = "guided",
        sharedPrefs = mock(),
    ) {
        var written: Boolean = initial
        override fun get(): Boolean = written
        override fun persist(value: Boolean, commit: Boolean) { written = value }
        override fun set(value: Boolean, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) { written = value }
    }

    private fun TestScope.viewModel(
        route: AudioRoute = AudioRoute.Speaker,
        observer: GuidedTryObserver = GuidedTryObserver(),
    ): Pair<GuidedTryViewModel, FakeBoolSetting> {
        val setting = FakeBoolSetting(false)
        val vm = GuidedTryViewModel(
            routeMonitor = FakeRouteMonitor(route),
            guidedTryObserver = observer,
            settings = mock<Settings>().also { },
            settingsFlag = setting,
            scope = backgroundScope,
        )
        runCurrent()
        return vm to setting
    }

    @Test
    fun `starts waiting for a headset`() = runTest {
        val (vm, _) = viewModel()
        assertEquals(GuidedTryStateMachine.Phase.WaitingForHeadset, vm.state.value.phase)
    }

    @Test
    fun `a microphone headset starts listening`() = runTest {
        val (vm, _) = viewModel(route = AudioRoute.Headset(hasMicrophone = true))
        assertEquals(GuidedTryStateMachine.Phase.Listening, vm.state.value.phase)
    }

    @Test
    fun `a headset without a microphone keeps waiting`() = runTest {
        val (vm, _) = viewModel(route = AudioRoute.Headset(hasMicrophone = false))
        assertEquals(GuidedTryStateMachine.Phase.WaitingForHeadset, vm.state.value.phase)
    }

    @Test
    fun `a matched pause confirms and spends the offer`() = runTest {
        val observer = GuidedTryObserver()
        val (vm, flag) = viewModel(route = AudioRoute.Headset(hasMicrophone = true), observer = observer)
        observer.onCommandMatched()
        runCurrent()
        assertEquals(GuidedTryStateMachine.Phase.Confirmed, vm.state.value.phase)
        assertEquals(true, flag.written)
    }

    @Test
    fun `dismiss dismisses and spends the offer`() = runTest {
        val (vm, flag) = viewModel()
        vm.dismiss()
        assertEquals(GuidedTryStateMachine.Phase.Dismissed, vm.state.value.phase)
        assertEquals(true, flag.written)
    }

    @Test
    fun `a headset appearing after the start is picked up`() = runTest {
        val monitor = FakeRouteMonitor(AudioRoute.Speaker)
        val setting = FakeBoolSetting(false)
        val vm = GuidedTryViewModel(
            routeMonitor = monitor,
            guidedTryObserver = GuidedTryObserver(),
            settings = mock(),
            settingsFlag = setting,
            scope = backgroundScope,
        )
        runCurrent()
        monitor.route.value = AudioRoute.Headset(hasMicrophone = true)
        runCurrent()
        assertEquals(GuidedTryStateMachine.Phase.Listening, vm.state.value.phase)
    }
}
