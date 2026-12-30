package au.com.shiftyjelly.pocketcasts.repositories.cloud

import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsNeverOutdated
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        val provider = AurisAccountSessionTokenProvider(tokens, TermsNeverOutdated)

        assertEquals("account-access", provider.currentToken())
    }

    @Test
    fun `nothing is sent when there is no session`() = runTest {
        val provider = AurisAccountSessionTokenProvider(FakeAccountTokens(access = null), TermsNeverOutdated)

        assertNull("no session, no bearer: callers fail closed", provider.currentToken())
    }

    @Test
    fun `a refusal asks the account to refresh once, never to exchange a credential`() = runTest {
        val tokens = FakeAccountTokens(access = "account-access")
        val provider = AurisAccountSessionTokenProvider(tokens, TermsNeverOutdated)

        provider.refreshToken()

        assertEquals("the session is refreshed through the account service", 1, tokens.refreshCalls)
    }

    @Test
    fun `a blank token counts as no session`() = runTest {
        val provider = AurisAccountSessionTokenProvider(FakeAccountTokens(access = "   "), TermsNeverOutdated)

        assertNull(provider.currentToken())
    }
}
