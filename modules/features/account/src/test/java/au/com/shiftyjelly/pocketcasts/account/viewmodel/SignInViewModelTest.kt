package au.com.shiftyjelly.pocketcasts.account.viewmodel

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.model.AuthResultModel
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.repositories.subscription.SubscriptionManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.CodeRequestResult
import au.com.shiftyjelly.pocketcasts.repositories.sync.LoginResult
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import java.net.UnknownHostException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.junit.MockitoJUnitRunner
import android.os.Looper
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * The two-step email flow.
 *
 * The step is what the screen renders, so a flow that never leaves the email field, or one that
 * jumps to the code field before the service accepted the request, is a broken sign-in that no
 * assertion about the request alone would catch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class SignInViewModelTest {

    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private val syncManager: SyncManager = mock()
    private val subscriptionManager: SubscriptionManager = mock()
    private val podcastManager: PodcastManager = mock()

    private fun viewModel() = SignInViewModel(syncManager, subscriptionManager, podcastManager)

    /**
     * Observe both fields the way the screen does.
     *
     * The view model posts its values, and a posted value is only delivered when the main looper
     * runs — which Robolectric does on the test thread once idle. Reading `.value` directly would
     * see only what was set synchronously and miss every post.
     */
    private fun observed(vm: SignInViewModel): Observed = Observed(vm)

    private class Observed(private val vm: SignInViewModel) {
        @Volatile var step: SignInViewModel.Step? = vm.step.value
        @Volatile var state: SignInState? = vm.signInState.value

        init {
            vm.step.observeForever { step = it }
            vm.signInState.observeForever { state = it }
        }

        fun awaitStep(expected: SignInViewModel.Step) {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                // Read the source, not the observer: a missed delivery would otherwise make this
                // wait forever on a stale local while the view model had already moved on.
                if (vm.step.value == expected) return
                Thread.sleep(10)
            }
            assertEquals("never reached step", expected, vm.step.value)
        }

        /**
         * Wait for a specific outcome.
         *
         * Waiting for "not Loading" is wrong in both directions: before the coroutine runs the value
         * is still the previous `Empty`, and a `postValue` can coalesce so `Loading` is never
         * observed at all. Name the state that is being waited for.
         */
        /**
         * Forget the last value before an action, so a state left over from a previous step cannot
         * be mistaken for that action's outcome. `postValue` coalesces, so the intermediate
         * `Loading` may never be observed and the previous value can be the first thing seen.
         */
        fun awaitState(predicate: (SignInState?) -> Boolean): SignInState {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                // Drive the looper so the coroutine's post is delivered, then read the LiveData
                // itself. Reading the observer's copy would wait on a delivery that may never come.
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val current = vm.signInState.value
                if (current != null && predicate(current)) return current
                Thread.sleep(10)
            }
            throw AssertionError("never observed the expected state; last was ${vm.signInState.value}")
        }

        fun awaitFailure(): SignInState.Failure = awaitState { it is SignInState.Failure } as SignInState.Failure

        fun awaitSuccess() = awaitState { it is SignInState.Success }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a requested code moves to the code step`() = runTest {
        whenever(syncManager.aurisRequestEmailCode(any())).thenReturn(CodeRequestResult.Requested)
        val vm = viewModel()
        val seen = observed(vm)

        vm.updateEmail("person@example.com")
        vm.requestCode()
        seen.awaitStep(SignInViewModel.Step.Code)

        assertEquals(SignInState.Empty, seen.state)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a request that did not reach the service stays on the email step and says so`() = runTest {
        whenever(syncManager.aurisRequestEmailCode(any()))
            .thenReturn(CodeRequestResult.Failed("Could not send the code. Check your connection and try again."))
        val vm = viewModel()
        val seen = observed(vm)

        vm.updateEmail("person@example.com")
        vm.requestCode()
        val state = seen.awaitFailure()

        // The code field would be a dead end: there is no code to type.
        assertEquals(SignInViewModel.Step.Email, seen.step)
        assertTrue("the failure explains the request: ${state.message}", state.message!!.contains("Could not send"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an invalid address asks for nothing`() = runTest {
        val vm = viewModel()
        val seen = observed(vm)

        vm.updateEmail("not-an-email")
        vm.requestCode()
        Thread.sleep(50) // give a wrongly-launched request time to happen, so `never` is meaningful

        verify(syncManager, never()).aurisRequestEmailCode(any())
        assertEquals(SignInViewModel.Step.Email, seen.step)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a short code is refused before it reaches the service`() = runTest {
        val vm = viewModel()
        val seen = observed(vm)
        vm.updateEmail("person@example.com")

        vm.updateCode("123")
        vm.signIn()
        Thread.sleep(50)

        verify(syncManager, never()).aurisSignInWithEmailCode(any(), any(), any())
        val state = seen.state
        assertTrue("the code is marked invalid", state is SignInState.Failure && state.errors.contains(SignInError.INVALID_CODE))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a six digit code signs in`() = runTest {
        whenever(syncManager.aurisSignInWithEmailCode(any(), any(), any()))
            .thenReturn(LoginResult.Success(AuthResultModel(token = AccessToken("token"), uuid = "account-uuid", isNewAccount = false)))
        val vm = viewModel()
        val seen = observed(vm)

        vm.updateEmail("person@example.com")
        vm.updateCode("123456")
        vm.signIn()

        val actual = seen.awaitSuccess()
        assertEquals(actual.toString(), SignInState.Success, actual)
        verify(podcastManager).refreshPodcastsAfterSignIn()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a refused code shows the reason and keeps the step for a retry`() = runTest {
        whenever(syncManager.aurisRequestEmailCode(any())).thenReturn(CodeRequestResult.Requested)
        whenever(syncManager.aurisSignInWithEmailCode(any(), any(), any()))
            .thenReturn(LoginResult.Failed("That code is not right, or it has expired. Request a new one.", null))
        val vm = viewModel()
        val seen = observed(vm)

        vm.updateEmail("person@example.com")
        vm.requestCode()
        seen.awaitStep(SignInViewModel.Step.Code)
        vm.updateCode("000000")
        assertEquals("000000", vm.code.value)

        vm.signIn()
        val state = seen.awaitFailure()
        assertTrue(state.message!!.contains("not right"))
        // A wrong code is retryable with the same code or a resend; only the code itself changed.
        assertEquals(SignInViewModel.Step.Code, vm.step.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `changing the email clears the code and returns to the email step`() = runTest {
        whenever(syncManager.aurisRequestEmailCode(any())).thenReturn(CodeRequestResult.Requested)
        val vm = viewModel()
        val seen = observed(vm)
        vm.updateEmail("person@example.com")
        vm.requestCode()
        seen.awaitStep(SignInViewModel.Step.Code)
        vm.updateCode("123456")

        vm.backToEmail()
        seen.awaitStep(SignInViewModel.Step.Email)
        assertEquals("a code typed for one address must not survive a change", "", vm.code.value)
    }
}
