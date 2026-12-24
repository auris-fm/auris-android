package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import java.time.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * Drives the guided first try's sheet over the player (spec onboarding.md,
 * guided first try): the three lines show at once and are done in order, each
 * ticked only when its recognized command ran and the player confirmed it. It
 * can be dismissed and is offered once — the offer is spent on dismiss and on
 * finishing alike.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GuidedTryViewModelTest {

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
        observer: GuidedTryObserver = GuidedTryObserver(),
    ): Pair<GuidedTryViewModel, FakeBoolSetting> {
        val setting = FakeBoolSetting(false)
        val vm = GuidedTryViewModel(
            guidedTryObserver = observer,
            settings = mock<Settings>().also { },
            settingsFlag = setting,
            scope = backgroundScope,
        )
        runCurrent()
        return vm to setting
    }

    @Test
    fun `all three lines start unticked`() = runTest {
        val (vm, _) = viewModel()
        assertTrue(vm.state.value.ticked.isEmpty())
        assertEquals(GuidedTryStateMachine.Phase.Showing, vm.state.value.phase)
    }

    @Test
    fun `a confirmed pause ticks its line without spending the offer`() = runTest {
        val observer = GuidedTryObserver()
        val (vm, flag) = viewModel(observer = observer)
        observer.arm(GuidedTryStateMachine.Command.Pause)
        observer.onPlaybackState(isPlaying = false, positionMs = 1_000)
        observer.disarm()
        runCurrent()
        assertEquals(setOf(GuidedTryStateMachine.Command.Pause), vm.state.value.ticked)
        assertEquals(GuidedTryStateMachine.Phase.Showing, vm.state.value.phase)
        assertEquals(false, flag.written)
    }

    @Test
    fun `out-of-order commands tick nothing`() = runTest {
        val observer = GuidedTryObserver()
        val (vm, _) = viewModel(observer = observer)
        observer.arm(GuidedTryStateMachine.Command.SkipAhead)
        observer.onPlaybackState(isPlaying = true, positionMs = 31_000)
        observer.disarm()
        runCurrent()
        assertTrue(vm.state.value.ticked.isEmpty())
    }

    @Test
    fun `all three in order finish and spend the offer`() = runTest {
        val observer = GuidedTryObserver()
        val (vm, flag) = viewModel(observer = observer)
        val positions = mapOf(
            GuidedTryStateMachine.Command.Pause to (false to 1_000),
            GuidedTryStateMachine.Command.Play to (true to 1_000),
            GuidedTryStateMachine.Command.SkipAhead to (true to 31_000),
        )
        for (c in GuidedTryStateMachine.ORDER) {
            observer.arm(c)
            observer.onPlaybackState(isPlaying = positions.getValue(c).first, positionMs = positions.getValue(c).second)
            observer.disarm()
            runCurrent()
        }
        assertEquals(GuidedTryStateMachine.Phase.Finished, vm.state.value.phase)
        assertEquals(true, flag.written)
    }

    @Test
    fun `dismiss dismisses and spends the offer`() = runTest {
        val (vm, flag) = viewModel()
        vm.dismiss()
        assertEquals(GuidedTryStateMachine.Phase.Dismissed, vm.state.value.phase)
        assertEquals(true, flag.written)
    }
}
