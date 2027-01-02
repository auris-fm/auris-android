package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession
import com.squareup.moshi.Moshi
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import retrofit2.HttpException
import retrofit2.Response

/**
 * Signing in by emailed code, end to end through the repository.
 *
 * The session the account service returns IS the account: unlike the Pocket Casts login there is no
 * `/user/…` record to fetch afterwards, so the only useful thing the caller can do is store it. A
 * test that stops at "a session was returned" would pass while the app stayed signed out.
 */
@RunWith(RobolectricTestRunner::class)
class AurisEmailCodeSignInTest {

    private fun session(email: String? = "person@example.com") = AurisSession(
        accessToken = AccessToken("access-1"),
        refreshToken = RefreshToken("refresh-2"),
        expiresIn = 900,
        account = AurisAccount(id = "account-1", email = email),
    )

    private class Harness(
        val service: SyncServiceManager = mock(),
        val accounts: SyncAccountManager = mock(),
        val settings: Settings = mock(),
    ) {
        val manager: SyncManagerImpl by lazy {
            SyncManagerImpl(
                eventHorizon = mock(),
                context = RuntimeEnvironment.getApplication(),
                settings = settings,
                syncAccountManager = accounts,
                syncServiceManager = service,
                sessionRefresher = mock(),
                termsAcceptanceGate = NoTermsFeeding,
                termsOutdated = MutableTermsReading(),
                termsHoldActionSignal = TermsHoldActionSignal(),
                moshi = Moshi.Builder().build(),
                notificationManager = mock(),
            )
        }
    }

    @Test
    fun `a valid code stores the session, so the app is signed in`() = runBlocking {
        val h = Harness()
        whenever(h.service.aurisEmailSignIn(any(), any(), any())).thenReturn(session())

        val result = h.manager.aurisSignInWithEmailCode(
            email = "person@example.com",
            code = "123456",
            signInSource = SignInSource.UserInitiated.SignInViewModel,
        )

        assertTrue("the sign-in succeeded", result is LoginResult.Success)
        val refresh = argumentCaptor<RefreshToken>()
        val access = argumentCaptor<AccessToken>()
        verify(h.accounts).addAccount(
            email = org.mockito.kotlin.eq("person@example.com"),
            uuid = org.mockito.kotlin.eq("account-1"),
            refreshToken = refresh.capture(),
            accessToken = access.capture(),
            loginIdentity = org.mockito.kotlin.eq(LoginIdentity.EmailCode),
        )
        assertEquals("the rotated refresh token is what gets stored", RefreshToken("refresh-2"), refresh.firstValue)
        assertEquals(AccessToken("access-1"), access.firstValue)
    }

    @Test
    fun `a refused code stores nothing`() = runBlocking {
        val h = Harness()
        whenever(h.service.aurisEmailSignIn(any(), any(), any())).thenAnswer {
            // 401 invalid_code: the service's answer that this code is wrong or expired.
            throw HttpException(
                Response.error<Any>(401, """{"error":"invalid_code"}""".toResponseBody()),
            )
        }

        val result = h.manager.aurisSignInWithEmailCode(
            email = "person@example.com",
            code = "000000",
            signInSource = SignInSource.UserInitiated.SignInViewModel,
        )

        assertTrue("a wrong code is a failure", result is LoginResult.Failed)
        verify(h.accounts, never()).addAccount(any(), any(), any(), any(), any())
    }

    @Test
    fun `only the invalid_code answer is reported as a wrong code`() = runBlocking {
        // A 401 is also what a bad token gets. Telling the user their code is wrong because the
        // route answered 401 for some other reason sends them to re-request a code that was fine.
        val h = Harness()
        whenever(h.service.aurisEmailSignIn(any(), any(), any())).thenAnswer {
            throw HttpException(
                Response.error<Any>(401, """{"error":"unauthorized"}""".toResponseBody()),
            )
        }

        val result = h.manager.aurisSignInWithEmailCode(
            "person@example.com",
            "123456",
            SignInSource.UserInitiated.SignInViewModel,
        )

        val message = (result as LoginResult.Failed).message
        assertTrue(
            "a 401 that is not invalid_code must not blame the code: $message",
            !message.contains("code is not right", ignoreCase = true),
        )
    }

    @Test
    fun `the address the service returns wins over the one typed`() = runBlocking {
        // The service is the authority on the account's address (it is the sign-up path too); a
        // typed address kept verbatim would show a different email than the account actually has.
        val h = Harness()
        whenever(h.service.aurisEmailSignIn(any(), any(), any())).thenReturn(session(email = "canonical@example.com"))

        h.manager.aurisSignInWithEmailCode("typed@example.com", "123456", SignInSource.UserInitiated.SignInViewModel)

        verify(h.accounts).addAccount(
            email = org.mockito.kotlin.eq("canonical@example.com"),
            uuid = any(),
            refreshToken = any(),
            accessToken = any(),
            loginIdentity = any(),
        )
    }

    @Test
    fun `a Google id token is exchanged for a stored session`() = runBlocking {
        val h = Harness()
        whenever(h.service.aurisGoogleSignIn(any(), any())).thenReturn(session())

        val result = h.manager.aurisSignInWithGoogle(
            idToken = "google-id-token",
            signInSource = SignInSource.UserInitiated.Onboarding,
        )

        assertTrue("the sign-in succeeded", result is LoginResult.Success)
        verify(h.service).aurisGoogleSignIn(org.mockito.kotlin.eq("google-id-token"), org.mockito.kotlin.any())
        // The session is the account: no second call to fetch a user record, and the tokens are stored.
        verify(h.accounts).addAccount(
            email = org.mockito.kotlin.eq("person@example.com"),
            uuid = org.mockito.kotlin.eq("account-1"),
            refreshToken = org.mockito.kotlin.any(),
            accessToken = org.mockito.kotlin.any(),
            loginIdentity = org.mockito.kotlin.eq(LoginIdentity.Google),
        )
    }

    @Test
    fun `a rejected Google token stores nothing`() = runBlocking {
        val h = Harness()
        whenever(h.service.aurisGoogleSignIn(any(), any())).thenAnswer {
            // A token minted for another app fails the audience check with a 401.
            throw HttpException(Response.error<Any>(401, """{"error":"invalid_token"}""".toResponseBody()))
        }

        val result = h.manager.aurisSignInWithGoogle("wrong-audience", SignInSource.UserInitiated.Onboarding)

        assertTrue(result is LoginResult.Failed)
        verify(h.accounts, never()).addAccount(any(), any(), any(), any(), any())
    }

    @Test
    fun `a code request reports accepted without claiming the address exists`() = runBlocking {
        val h = Harness()

        val result = h.manager.aurisRequestEmailCode("person@example.com")

        assertEquals(CodeRequestResult.Requested, result)
    }

    @Test
    fun `a code request that cannot reach the service reports a failed request, not a bad address`() = runBlocking {
        val h = Harness()
        whenever(h.service.aurisEmailCode(any())).thenAnswer {
            throw java.net.UnknownHostException("network unreachable")
        }

        val result = h.manager.aurisRequestEmailCode("person@example.com")

        assertTrue("a failed request is a failure", result is CodeRequestResult.Failed)
        val message = (result as CodeRequestResult.Failed).message
        // The address is not something this call can be wrong about: an unknown email is the
        // sign-up path, and a send limit is invisible through this endpoint. The failure is the
        // request, and the message must not suggest otherwise.
        assertTrue(
            "the message is about the request, not the address: $message",
            !message.contains("account", ignoreCase = true) &&
                !message.contains("exist", ignoreCase = true) &&
                !message.contains("registered", ignoreCase = true),
        )
    }

    @Test
    fun `a rate-limited code request does not advance to the code step`() = runBlocking {
        val harness = Harness()
        runBlocking {
            whenever(harness.service.aurisEmailCode(org.mockito.kotlin.any()))
                .thenThrow(retrofit2.HttpException(retrofit2.Response.error<Unit>(429, "".toResponseBody(null))))
        }

        val result = harness.manager.aurisRequestEmailCode("user@example.com")

        assertTrue("a 429 sent nothing; the screen must stay on the email step", result is CodeRequestResult.Failed)
        assertTrue(
            "the message is the fixed wording, not transport vocabulary",
            (result as CodeRequestResult.Failed).message.startsWith("Could not send the code"),
        )
    }
}
