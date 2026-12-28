package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.TermsOfService
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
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

    private fun gate(): TermsAcceptanceGate = TermsAcceptanceGate(
        org.robolectric.RuntimeEnvironment.getApplication(),
        accounts,
        service,
        dagger.Lazy { AurisSessionRefresher(accounts, service, NoTermsFeeding) },
    )

    @Before
    fun setUp() {
        service = mock()
        accounts = mock()
    }

    private fun account(termsCurrent: Boolean?) = AurisAccount(id = "acct-1", termsCurrent = termsCurrent)

    private fun session(accessToken: String = "access-new", termsCurrent: Boolean = true) = AurisSession(
        accessToken = AccessToken(accessToken),
        refreshToken = RefreshToken("refresh-2"),
        expiresIn = 900,
        account = account(termsCurrent = termsCurrent),
    )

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
        whenever(accounts.getAccessToken()).thenReturn(AccessToken("access-1"))
        whenever(service.aurisAcceptTerms(eq(AccessToken("access-1")), eq(TermsOfService.CURRENT_VERSION)))
            .thenReturn(session(accessToken = "access-new", termsCurrent = true))
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))

        g.accept()

        verify(accounts).setAccessToken(AccessToken("access-new"))
        assertFalse("the session said terms_current true", g.outdated.value)
    }

    @Test
    fun `a 409 means the app is stale - the hold stands and the caller is told`() = runBlocking {
        whenever(accounts.getAccessToken()).thenReturn(AccessToken("access-1"))
        whenever(service.aurisAcceptTerms(any(), any())).thenAnswer {
            throw HttpException(
                Response.error<Any>(409, """{"error":"terms_outdated"}""".toResponseBody("application/json".toMediaType())),
            )
        }
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))

        assertThrows(TermsStaleException::class.java) { runBlocking { g.accept() } }
        assertTrue("a refused acceptance does not lift the hold", g.outdated.value)
    }

    @Test
    fun `a failed acceptance other than 409 propagates and the hold stands`() = runBlocking {
        whenever(accounts.getAccessToken()).thenReturn(AccessToken("access-1"))
        whenever(service.aurisAcceptTerms(any(), any())).thenAnswer {
            throw HttpException(
                Response.error<Any>(500, """{"error":"server"}""".toResponseBody("application/json".toMediaType())),
            )
        }
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))

        assertThrows(HttpException::class.java) { runBlocking { g.accept() } }
        assertTrue(g.outdated.value)
    }

    @Test
    fun `signing out clears the state`() {
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))
        g.clear()
        assertFalse(g.outdated.value)
    }
}
