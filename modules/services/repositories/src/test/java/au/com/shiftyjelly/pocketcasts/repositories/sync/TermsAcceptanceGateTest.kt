package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.TermsOfService
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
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
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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

    private fun gate(): TermsAcceptanceGate = TermsAcceptanceGate(RuntimeEnvironment.getApplication(), service)

    @Before
    fun setUp() {
        service = mock()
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
    fun `accepting posts the version the notice showed and lifts the hold`() = runBlocking {
        whenever(service.aurisAcceptTerms(TermsOfService.CURRENT_VERSION)).thenAnswer { }
        val g = gate()
        g.updateFromSession(account(termsCurrent = false))

        g.accept()

        assertFalse(g.outdated.value)
    }

    @Test
    fun `a 409 means the app is stale - the hold stands and the caller is told`() = runBlocking {
        whenever(service.aurisAcceptTerms(TermsOfService.CURRENT_VERSION)).thenAnswer {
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
        whenever(service.aurisAcceptTerms(TermsOfService.CURRENT_VERSION)).thenAnswer {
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

    @Test
    fun `acceptance really goes to the service with the shown version`() = runBlocking {
        whenever(service.aurisAcceptTerms(TermsOfService.CURRENT_VERSION)).thenAnswer { }
        gate().accept(TermsOfService.CURRENT_VERSION)
        verify(service).aurisAcceptTerms(TermsOfService.CURRENT_VERSION)
    }
}
