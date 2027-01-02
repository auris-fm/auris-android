package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisTermsAcceptance
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import retrofit2.HttpException
import retrofit2.Response

/**
 * The gate is the app's whole memory of whether the account still owes a terms acceptance
 * (docs/specs/accounts.md#accounts): sessions feed it, the notice lifts it, and the hold it
 * creates must survive an app restart, because the upload pause is only real if it does.
 */
@RunWith(RobolectricTestRunner::class)
class TermsAcceptanceGateTest {

    private lateinit var service: SyncServiceManager
    private lateinit var accounts: SyncAccountManager
    private lateinit var syncManager: SyncManager

    private fun gate(): TermsAcceptanceGate = TermsAcceptanceGate(
        org.robolectric.RuntimeEnvironment.getApplication(),
        accounts,
        service,
        dagger.Lazy { syncManager },
        dagger.Lazy { AurisSessionRefresher(accounts, service, NoTermsFeeding) },
    )

    /**
     * The token path the acceptance rides, faked to answer directly: the path's own behaviour
     * (renewal, retry) is SyncManagerImpl's, covered there — the gate's contract starts at what
     * the path RETURNS or THROWS.
     */
    private suspend fun tokenPathAnswers(acceptance: AurisTermsAcceptance? = null) {
        whenever(
            syncManager.getCacheTokenOrLogin<AurisTermsAcceptance>(any(), any()),
        ).thenAnswer { acceptance ?: throw AssertionError("no acceptance configured") }
    }

    private suspend fun tokenPathThrows(code: Int) {
        whenever(
            syncManager.getCacheTokenOrLogin<AurisTermsAcceptance>(any(), any()),
        ).thenThrow(
            HttpException(
                Response.error<Any>(code, """{"error":"terms_outdated"}""".toResponseBody("application/json".toMediaType())),
            ),
        )
    }

    private fun acceptance(accessToken: String = "access-new", termsCurrent: Boolean = true) = AurisTermsAcceptance(
        accessToken = AccessToken(accessToken),
        expiresIn = 900,
        account = account(termsCurrent = termsCurrent),
    )

    @Before
    fun setUp() {
        service = mock()
        accounts = mock()
        syncManager = mock()
    }

    private fun account(termsCurrent: Boolean?) = AurisAccount(id = "acct-1", termsCurrent = termsCurrent)

    @Test
    fun `an account on older terms reads outdated`() {
        gate().updateFromSession(account(termsCurrent = false))
        assertTrue(gate().outdated.value)
    }

    @Test
    fun `a current account does not read outdated`() {
        gate().updateFromSession(account(termsCurrent = false))
        gate().updateFromSession(account(termsCurrent = true))
        assertFalse(gate().outdated.value)
    }

    @Test
    fun `an absent terms_current reads as current, not as outdated`() {
        gate().updateFromSession(account(termsCurrent = null))
        assertFalse(gate().outdated.value)
    }

    @Test
    fun `the hold survives a fresh gate - an app restart cannot lift it`() {
        gate().updateFromSession(account(termsCurrent = false))
        assertTrue("a restarted process reads the persisted hold", gate().outdated.value)
    }

    @Test
    fun `a server refusal marks the gate outdated at once`() {
        val g = gate()
        assertFalse(g.outdated.value)
        g.markOutdated()
        assertTrue(g.outdated.value)
    }

    @Test
    fun `accepting posts the shown version with the session bearer, adopts the new token and lifts the hold`() = runBlocking {
        tokenPathAnswers(acceptance(accessToken = "access-new", termsCurrent = true))
        whenever(accounts.getAccount()).thenReturn(android.accounts.Account("owner", "type"))
        val g = gate()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        g.updateFromSession(account(termsCurrent = false))

        val policy = TermsHoldNotificationPolicy(context.getSharedPreferences("TermsAcceptance", Context.MODE_PRIVATE))
        policy.onPosted()
        assertFalse(policy.shouldPost())

        assertEquals(TermsAcceptanceOutcome.ACCEPTED, g.accept())

        verify(accounts).setAccessToken(AccessToken("access-new"))
        assertFalse("the acceptance said terms_current true", g.outdated.value)
        assertTrue("agreeing ends the hold episode: a later hold may post again", policy.shouldPost())
    }

    @Test
    fun `agreeing clears the posted hold notification from the shade`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = androidx.core.app.NotificationManagerCompat.from(context)
        manager.notify(Settings.NotificationId.TERMS_HOLD.value, androidx.core.app.NotificationCompat.Builder(context, "termsHold").setSmallIcon(android.R.drawable.ic_dialog_info).build())
        assertTrue("precondition: the hold notification is in the shade", manager.activeNotifications.any { it.id == Settings.NotificationId.TERMS_HOLD.value })
        tokenPathAnswers(acceptance(accessToken = "access-new", termsCurrent = true))
        whenever(accounts.getAccount()).thenReturn(android.accounts.Account("owner", "type"))
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))

        assertEquals(TermsAcceptanceOutcome.ACCEPTED, g.accept())

        assertFalse("the agreed notification must not linger", manager.activeNotifications.any { it.id == Settings.NotificationId.TERMS_HOLD.value })
    }

    @Test
    fun `an acceptance whose commit is dropped does not lift the hold`() = runBlocking {
        // A sign-out or account switch mid-call: the account the call started from is gone by
        // the time the answer returns, so the refresher refuses the commit and the answer must
        // not land on whatever account is current now — the hold stands.
        tokenPathAnswers(acceptance(termsCurrent = true))
        whenever(accounts.getAccount()).thenReturn(
            android.accounts.Account("owner", "type"),
            android.accounts.Account("someone-else", "type"),
        )
        val g = gate()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val policy = TermsHoldNotificationPolicy(context.getSharedPreferences("TermsAcceptance", Context.MODE_PRIVATE))
        policy.onPosted()
        g.updateFromSession(account(termsCurrent = false))

        assertEquals(TermsAcceptanceOutcome.FAILED, g.accept())

        verify(accounts, org.mockito.kotlin.never()).setAccessToken(any())
        assertTrue("a dropped commit leaves the hold standing", g.outdated.value)
        assertFalse("a failed acceptance is not an agreement: the cap stands", policy.shouldPost())
    }

    @Test
    fun `a 409 means the app is stale - the hold stands and the caller is told`() = runBlocking {
        tokenPathThrows(code = 409)
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))

        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val policy = TermsHoldNotificationPolicy(context.getSharedPreferences("TermsAcceptance", Context.MODE_PRIVATE))
        policy.onPosted()

        assertEquals(TermsAcceptanceOutcome.STALE, g.accept())
        assertTrue("a refused acceptance does not lift the hold", g.outdated.value)
        assertFalse("a stale answer is not an agreement: the hold episode continues", policy.shouldPost())
    }

    @Test
    fun `a failed acceptance other than 409 propagates and the hold stands`() = runBlocking {
        tokenPathThrows(code = 500)
        val g = gate()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val policy = TermsHoldNotificationPolicy(context.getSharedPreferences("TermsAcceptance", Context.MODE_PRIVATE))
        policy.onPosted()
        g.updateFromSession(account(termsCurrent = false))

        assertEquals(TermsAcceptanceOutcome.FAILED, g.accept())
        assertTrue(g.outdated.value)
        assertFalse("a failed acceptance is not an agreement: the cap stands", policy.shouldPost())
    }

    @Test
    fun `signing out clears the state`() {
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))
        g.clear()
        assertFalse(g.outdated.value)
    }

    @Test
    fun `signing out also resets the hold notification's once-cap`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val g = gate()
        val policy = TermsHoldNotificationPolicy(context.getSharedPreferences("TermsAcceptance", Context.MODE_PRIVATE))
        policy.onPosted()
        assertFalse(policy.shouldPost())
        g.clear()
        assertTrue(policy.shouldPost())
    }
}
