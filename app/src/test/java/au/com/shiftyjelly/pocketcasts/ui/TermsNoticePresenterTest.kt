package au.com.shiftyjelly.pocketcasts.ui

import android.app.Application
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceOutcome
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsDialogGuard
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldNotification
import au.com.shiftyjelly.pocketcasts.ui.helper.TermsNoticePresenter
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The notice's ONE shared flow (TermsNoticePresenter), the one the account screen hosts on a
 * host without a MainActivity (automotive). It covers what the two hosts share: the dialog
 * opens through the process-wide guard, opening it releases the hold notification's once-cap,
 * and Agree posts through the gate.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [35])
class TermsNoticePresenterTest {
    @get:Rule val hiltRule = HiltAndroidRule(this)

    private val appContext: Application = ApplicationProvider.getApplicationContext()

    /** An AppCompat-themed context: the notice is an AlertDialog and needs one. */
    private val context by lazy {
        ContextThemeWrapper(appContext, androidx.appcompat.R.style.Theme_AppCompat_Light)
    }
    private val guard = TermsDialogGuard()
    private lateinit var notification: TermsHoldNotification

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun termsDialogs(): List<AlertDialog> = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().filter { it.isShowing }

    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val host = TestLifecycleOwner().apply { registry.currentState = Lifecycle.State.RESUMED }

    private fun presenter(
        gate: TermsAcceptanceGate,
        scope: CoroutineScope,
        lifecycleOwner: LifecycleOwner = host,
    ) = TermsNoticePresenter(
        context = context,
        scope = scope,
        lifecycleOwner = lifecycleOwner,
        termsAcceptanceGate = gate,
        termsHoldNotification = notification,
        termsDialogGuard = guard,
    )

    @Test
    fun `the host with no MainActivity opens the notice through the guard, releases the cap and posts nothing`() = runBlocking {
        hiltRule.inject()
        notification = mock()
        val gate = mock<TermsAcceptanceGate>()
        val dispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(dispatcher)

        val opened = presenter(gate, scope).show()

        idle()
        assertTrue("the notice opens", opened)
        assertTrue("the dialog shows", termsDialogs().size == 1)
        verify(notification).onNoticeOpened()
        verify(gate, never()).accept(any())
        assertFalse("the guard holds while the notice shows", guard.canShow())
    }

    @Test
    fun `a host destroyed with the notice showing releases the guard`() = runBlocking {
        hiltRule.inject()
        notification = mock()
        val gate = mock<TermsAcceptanceGate>()
        val dispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(dispatcher)
        val owner = TestLifecycleOwner().apply { registry.currentState = Lifecycle.State.RESUMED }

        presenter(gate, scope, owner).show()
        idle()
        assertFalse("the guard is held while the notice shows", guard.canShow())

        // A rotation or theme change: the host is destroyed with the dialog open (its
        // window leaks without the dismiss listener running).
        owner.registry.currentState = Lifecycle.State.DESTROYED

        assertTrue("the destroyed host must not leave the guard held", guard.canShow())
    }

    @Test
    fun `a host destroyed during the acceptance releases the guard`() = runBlocking {
        hiltRule.inject()
        notification = mock()
        val gate = mock<TermsAcceptanceGate>()
        val answer = CompletableDeferred<TermsAcceptanceOutcome>()
        runBlocking {
            org.mockito.kotlin.doSuspendableAnswer<TermsAcceptanceOutcome> { answer.await() }
                .`when`(gate).accept(any())
        }
        val dispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(dispatcher)

        presenter(gate, scope).show()
        idle()
        termsDialogs().single().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse("the guard is held while accept() is in flight", guard.canShow())

        // The host is destroyed mid-call: its scope is cancelled. The acceptance runs
        // NonCancellable, so the guard is released when the answer lands even though the
        // host's collector is gone.
        scope.cancel()
        answer.complete(TermsAcceptanceOutcome.ACCEPTED)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue("a cancelled host must not leave the guard held", guard.canShow())
    }

    @Test
    fun `Agree on the hosted notice posts through the gate and releases the guard`() = runBlocking {
        hiltRule.inject()
        notification = mock()
        val gate = mock<TermsAcceptanceGate>()
        whenever(gate.accept(any())).thenReturn(TermsAcceptanceOutcome.ACCEPTED)
        val dispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(dispatcher)

        presenter(gate, scope).show()
        idle()
        termsDialogs().single().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        dispatcher.scheduler.advanceUntilIdle()

        verify(gate).accept(any())
        assertTrue("ACCEPTED releases the guard", guard.canShow())
    }
}
