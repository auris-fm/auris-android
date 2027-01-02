package au.com.shiftyjelly.pocketcasts.ui

import android.app.Application
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceOutcome
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsDialogGuard
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldNotification
import au.com.shiftyjelly.pocketcasts.ui.helper.TermsNoticePresenter
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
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
 * and Agree posts through the gate. Uses the presenters module's policy class directly.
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

    private fun presenter(
        gate: TermsAcceptanceGate,
        scope: CoroutineScope,
    ) = TermsNoticePresenter(
        context = context,
        scope = scope,
        termsAcceptanceGate = gate,
        termsHoldNotification = notification,
        termsDialogGuard = guard,
    )

    @Test
    fun `the host with no MainActivity opens the notice through the guard, releases the cap and posts nothing`() = runBlocking {
        hiltRule.inject()
        notification = mock()
        val gate = mock<TermsAcceptanceGate>()
        val scope = TestScope()

        val opened = presenter(gate, scope).show()

        idle()
        assertTrue("the notice opens", opened)
        assertTrue("the dialog shows", termsDialogs().size == 1)
        verify(notification).onNoticeOpened()
        assertFalse("the guard holds while the notice shows", guard.canShow())
    }

    @Test
    fun `Agree on the hosted notice posts through the gate and releases the guard`() = runBlocking {
        hiltRule.inject()
        notification = mock()
        val gate = mock<TermsAcceptanceGate>()
        whenever(gate.accept(any())).thenReturn(TermsAcceptanceOutcome.ACCEPTED)
        val scope = Dispatchers.Default.run { CoroutineScope(SupervisorJob()) }

        presenter(gate, scope).show()
        idle()
        val dialog = termsDialogs().single()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil { guard.canShow() }

        verify(gate).accept(any())
        assertTrue("ACCEPTED releases the guard", guard.canShow())
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            idle()
            if (System.nanoTime() > deadline) throw AssertionError("condition never became true")
            Thread.sleep(10)
        }
    }
}
