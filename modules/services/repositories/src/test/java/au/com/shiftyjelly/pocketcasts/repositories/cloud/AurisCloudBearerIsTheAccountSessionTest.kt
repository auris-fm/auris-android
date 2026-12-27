package au.com.shiftyjelly.pocketcasts.repositories.cloud

import android.accounts.AuthenticatorException
import au.com.shiftyjelly.pocketcasts.repositories.sync.RefreshTokenWrapper
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One session serves sync, the cloud assistant and voice sharing (docs/specs/accounts.md#apps):
 * the bearer every cloud call presents is the account session's access token, and there is no
 * second sign-in — no exchange against a token route, and no static `user_<uuid>` fallback.
 */
class AurisCloudBearerIsTheAccountSessionTest {
    private class FakeAccountTokens(private val access: String?, private val refresh: String? = "refresh-1") : AurisAccountTokenProviding {
        var refreshCalls = 0
        override suspend fun accessToken(): String? = access
        override fun peekAccessToken(): String? = access
        override fun refreshToken(): String? = refresh
        override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
            refreshCalls++
            return access
        }
    }

    @Test
    fun `the cloud bearer is the account session's access token`() = runTest {
        val tokens = FakeAccountTokens(access = "account-access")
        val provider = AurisAccountSessionTokenProvider(tokens)

        assertEquals("account-access", provider.currentToken())
    }

    @Test
    fun `nothing is sent when there is no session`() = runTest {
        val provider = AurisAccountSessionTokenProvider(FakeAccountTokens(access = null))

        assertNull("no session, no bearer: callers fail closed", provider.currentToken())
    }

    @Test
    fun `a refusal asks the account to refresh once, never to exchange a credential`() = runTest {
        val tokens = FakeAccountTokens(access = "account-access")
        val provider = AurisAccountSessionTokenProvider(tokens)

        provider.refreshToken()

        assertEquals("the session is refreshed through the account service", 1, tokens.refreshCalls)
    }

    /**
     * The session read that hits the Keystore. On-device the account read crosses AccountManager's
     * authenticator, which reports a busy-Keystore failure as a remote error, so it arrives as an
     * AuthenticatorException; an offline refresh arrives as an IOException and is not caught. The
     * in-process refresh read throws the TransientFailure itself.
     */
    private class ThrowingAccountTokens(
        private val accountRead: () -> Nothing = { throw AuthenticatorException("The refresh token cannot be read right now") },
    ) : AurisAccountTokenProviding {
        override suspend fun accessToken(): String? = accountRead()
        override fun peekAccessToken(): String? = "account-access"
        override fun refreshToken(): String? = throw RefreshTokenWrapper.TransientFailure()
        override suspend fun refreshAccessToken(observedAccessToken: String?): String? = throw RefreshTokenWrapper.TransientFailure()
    }

    @Test
    fun `a busy Keystore counts as no token, not a thrown error`() = runTest {
        val provider = AurisAccountSessionTokenProvider(ThrowingAccountTokens())

        assertNull(
            "the caller fails closed the way it does for no token",
            provider.currentToken(),
        )
    }

    @Test
    fun `an authenticator that cannot answer counts as no token, not a thrown error`() = runTest {
        val provider = AurisAccountSessionTokenProvider(
            ThrowingAccountTokens { throw AuthenticatorException("authenticator failed") },
        )

        assertNull(
            "the caller fails closed the way it does for no token",
            provider.currentToken(),
        )
    }

    @Test
    fun `an offline refresh still throws as a network failure, not no token`() = runTest {
        val provider = AurisAccountSessionTokenProvider(
            ThrowingAccountTokens { throw IOException("Unable to resolve host") },
        )

        val error = runCatching { provider.currentToken() }.exceptionOrNull()

        assertTrue("an offline read is a network failure, not a missing session", error is IOException)
    }

    @Test
    fun `a busy Keystore leaves the renewal quiet and the session standing`() = runTest {
        val provider = AurisAccountSessionTokenProvider(ThrowingAccountTokens())

        // Must not throw: a busy Keystore means "cannot renew now", and the session stands.
        provider.refreshToken()
    }

    @Test
    fun `a blank token counts as no session`() = runTest {
        val provider = AurisAccountSessionTokenProvider(FakeAccountTokens(access = "   "))

        assertNull(provider.currentToken())
    }
}
