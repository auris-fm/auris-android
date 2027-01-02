package au.com.shiftyjelly.pocketcasts.ui

import android.app.Dialog
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceOutcome
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsDialogGuard
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsNoticeOpener
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The foreground terms notice, driven through the REAL activity: which answer holds the
 * process-wide `TermsDialogGuard` and which releases it (ACCEPTED and FAILED release, STALE
 * hands the guard to the stale dialog), and what a cancel or Not now does.
 *
 * The wiring that decides when the flag moves lives in `MainActivity.showTermsForegroundDialog`,
 * and the signed-out check in `MainActivity`'s collector — this is the control that fails if
 * that wiring regresses (the dismissal listener releasing unconditionally, a STALE hand-off
 * dropping the guard, or the signed-in check being dropped, each fail here).
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [35])
class TermsForegroundDialogWiringTest {
    @get:Rule val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var theme: Theme

    @Inject lateinit var termsNoticeOpener: TermsNoticeOpener

    @Inject lateinit var termsDialogGuard: TermsDialogGuard

    private val outdated = MutableStateFlow(false)
    private var acceptOutcome = CompletableDeferred<TermsAcceptanceOutcome>()
    private lateinit var gate: TermsAcceptanceGate
    private lateinit var syncManager: SyncManager
    private val controllers = mutableListOf<ActivityController<MainActivity>>()

    private fun idleMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        com.google.firebase.FirebaseApp.initializeApp(app)
        @Suppress("DEPRECATION")
        android.provider.Settings.Secure.putString(
            app.contentResolver,
            android.provider.Settings.System.ANDROID_ID,
            "testdev1",
        )
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(app)
        hiltRule.inject()

        // A fresh install's theme preference is the one MainActivity's first setup picks;
        // without this the theme observer recreates the activity mid-test.
        theme.activeTheme = Theme.ThemeType.LIGHT

        gate = mock()
        whenever(gate.outdated).thenReturn(outdated as StateFlow<Boolean>)
        runBlocking {
            doSuspendableAnswer<TermsAcceptanceOutcome> { acceptOutcome.await() }
                .`when`(gate).accept(any())
        }
        syncManager = mock()
        whenever(syncManager.isLoggedIn()).thenReturn(true)
    }

    @After
    fun tearDown() {
        // Destroy every activity this test launched: a controller left alive leaves its
        // collectors and background work running into the next test in the module.
        controllers.forEach { runCatching { it.destroy() } }
        controllers.clear()
    }

    /**
     * Launches the activity and swaps the injected gate and sync manager for the controlled
     * doubles. `create()` has run but the lifecycle has not reached STARTED, so the terms
     * collector (which starts at STARTED) reads the swapped fields and not the real singleton.
     */
    private fun activity(): ActivityController<MainActivity> {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
            .also { controllers += it }
        controller.get().termsAcceptanceGate = gate
        controller.get().syncManager = syncManager
        controller.start()
        controller.resume()
        return controller
    }

    private fun termsDialogs(): List<AlertDialog> = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().filter { it.isShowing }

    /** Stops and restarts the activity: the STARTED collectors run again, as on a return. */
    private fun ActivityController<MainActivity>.foregroundReturn() {
        pause()
        stop()
        idleMainLooper()
        restart()
        start()
        resume()
        idleMainLooper()
    }

    @Test
    fun `a request that pends before the collector starts opens the notice once the activity does`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
            .also { controllers += it }
        controller.get().termsAcceptanceGate = gate
        controller.get().syncManager = syncManager
        // The ask lands while the activity is only CREATED: another activity (onboarding,
        // sign-in, the relay) can be on top, or the STARTED collector not subscribed yet.
        termsNoticeOpener.requestOpen()
        idleMainLooper()
        assertTrue("created-but-not-started shows nothing yet", termsDialogs().isEmpty())

        controller.start()
        controller.resume()
        idleMainLooper()
        assertEquals("the pending ask opens the notice once the activity is up", 1, termsDialogs().size)
    }

    @Test
    fun `a held action re-offers the notice even after Not now`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        // Not now dismisses the notice for this foreground visit.
        termsDialogs().single().getButton(Dialog.BUTTON_NEGATIVE).performClick()
        idleMainLooper()
        assertTrue(termsDialogs().isEmpty())

        // The held action arrives (a held voice turn or a held sync): the handler decided this
        // is the foreground and asked through the one opener — the notice comes back without
        // waiting for a server answer (docs/specs/accounts.md, After "Not now").
        termsNoticeOpener.requestOpen()
        idleMainLooper()
        assertEquals(1, termsDialogs().size)
    }

    @Test
    fun `agreement is held across the acceptance, so a foreground return does not stack a dialog`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        // Agree closes its dialog at once while accept() is still in flight.
        termsDialogs().single().getButton(Dialog.BUTTON_POSITIVE).performClick()
        idleMainLooper()
        assertTrue(termsDialogs().isEmpty())

        // Foreground return during the acceptance: the guard is still held, no dialog.
        controller.foregroundReturn()
        assertTrue(termsDialogs().isEmpty())

        // The outcome lands: the guard is released and the next foreground return shows it.
        acceptOutcome.complete(TermsAcceptanceOutcome.ACCEPTED)
        idleMainLooper()
        controller.foregroundReturn()
        assertEquals(1, termsDialogs().size)
    }

    @Test
    fun `a failed acceptance releases the guard, so the notice returns on the next foreground`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        termsDialogs().single().getButton(Dialog.BUTTON_POSITIVE).performClick()
        idleMainLooper()
        // Still held while accept() is in flight.
        controller.foregroundReturn()
        assertTrue(termsDialogs().isEmpty())

        // The outcome lands as FAILED (no answer, or the commit was dropped): released.
        acceptOutcome.complete(TermsAcceptanceOutcome.FAILED)
        idleMainLooper()
        controller.foregroundReturn()
        assertEquals(1, termsDialogs().size)
    }

    @Test
    fun `a stale flag while signed out shows no notice`() {
        whenever(syncManager.isLoggedIn()).thenReturn(false)
        activity()
        outdated.value = true
        idleMainLooper()

        // The gate is cleared on sign-out; a stale persisted flag must not put the notice
        // up over the sign-in screen.
        assertTrue(termsDialogs().isEmpty())
    }

    @Test
    fun `a pending request that outlives a sign-out opens nothing`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
            .also { controllers += it }
        controller.get().termsAcceptanceGate = gate
        controller.get().syncManager = syncManager
        whenever(syncManager.isLoggedIn()).thenReturn(false)
        termsNoticeOpener.requestOpen()
        controller.start()
        controller.resume()
        idleMainLooper()

        // The ask was made signed-in (the handler runs app-lifetime), but the user signed
        // out before MainActivity could act on it: the pending flag must not put the notice
        // up over a signed-out app, and it must not linger to fire after the next sign-in.
        assertTrue(termsDialogs().isEmpty())
        assertFalse(termsNoticeOpener.pending.value)
    }

    @Test
    fun `a cancel (back or a tap outside) releases the guard at once`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        // Cancelling the dialog answers nothing: no onAgree/onNotNow runs.
        termsDialogs().single().cancel()
        idleMainLooper()

        controller.foregroundReturn()
        assertEquals(1, termsDialogs().size)
    }

    @Test
    fun `Not now releases the guard and suppresses the notice for the rest of the launch`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        termsDialogs().single().getButton(Dialog.BUTTON_NEGATIVE).performClick()
        idleMainLooper()

        controller.foregroundReturn()
        assertTrue(termsDialogs().isEmpty())
    }

    @Test
    fun `the notice shows again after the activity is recreated with it open`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        // A rotation or theme change: the activity is recreated with the dialog open; the
        // dialog's window leaks without its dismiss listener, so the presenter's ON_DESTROY
        // rule must release the process-wide guard for the new instance.
        controller.pause().stop().destroy()
        controllers.remove(controller)
        idleMainLooper()
        assertTrue("the destroyed host released the process-wide guard", termsDialogGuard.canShow())
        // The recreated instance is a fresh start of the same launch: the "Not now" flag is
        // per instance (a new launch would show the still-outdated notice).
        val intent = android.content.Intent(controller.get(), MainActivity::class.java)
        val recreated = Robolectric.buildActivity(MainActivity::class.java, intent)
            .also { controllers += it }
        recreated.create(android.os.Bundle())
        recreated.get().termsAcceptanceGate = gate
        recreated.get().syncManager = syncManager
        recreated.start()
        recreated.resume()
        idleMainLooper()

        assertEquals("the recreated activity shows the notice again", 1, termsDialogs().size)
    }

    @Test
    fun `a recreated activity does not replay the tap intent`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        termsDialogs().single().getButton(Dialog.BUTTON_NEGATIVE).performClick()
        idleMainLooper()
        assertTrue(termsDialogs().isEmpty())
        controller.pause().stop().destroy()
        controllers.remove(controller)
        idleMainLooper()
        assertTrue("the destroyed host released the guard", termsDialogGuard.canShow())

        // A rotation or theme change: a fresh instance with a SAVED STATE gets the same tap
        // intent. maybeOpenTermsNotice runs before the collector and would open the notice
        // for the tap — the rotate must not undo "Not now". Checked at CREATED: the tap path
        // has run by then, the collector (STARTED) has not.
        val intent = android.content.Intent(controller.get(), MainActivity::class.java)
            .putExtra(au.com.shiftyjelly.pocketcasts.repositories.sync.EXTRA_OPEN_TERMS_NOTICE, true)
        val recreated = Robolectric.buildActivity(MainActivity::class.java, intent)
            .also { controllers += it }
        recreated.create(android.os.Bundle())
        recreated.get().termsAcceptanceGate = gate
        recreated.get().syncManager = syncManager
        idleMainLooper()
        assertTrue("the tap intent must not be replayed on a recreate", ShadowDialog.getShownDialogs().none { it is AlertDialog && it.isShowing })

        // Bound the difference is only the saved state: the same intent on a fresh launch
        // reaches the tap path (it runs before STARTED), so the create() half is the witness.
        // With a saved state it did not run (no dialog at CREATED, above).
    }

    @Test
    fun `STALE hands the guard to the stale dialog, which keeps it until it is closed`() {
        val controller = activity()
        outdated.value = true
        idleMainLooper()
        assertEquals(1, termsDialogs().size)

        termsDialogs().single().getButton(Dialog.BUTTON_POSITIVE).performClick()
        idleMainLooper()
        acceptOutcome.complete(TermsAcceptanceOutcome.STALE)
        idleMainLooper()
        // The stale variant is up.
        assertEquals(1, termsDialogs().size)

        // A foreground return while it is up must not stack another notice on it.
        controller.foregroundReturn()
        assertEquals(1, termsDialogs().size)

        // Closing the stale dialog releases the guard: the next foreground return shows it.
        termsDialogs().single().dismiss()
        idleMainLooper()
        controller.foregroundReturn()
        assertEquals(1, termsDialogs().size)
    }
}
