package au.com.shiftyjelly.pocketcasts.repositories.cloud

import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsOutdatedReading
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The terms hold is a null bearer (docs/specs/accounts.md#accounts): every cloud caller already
 * fails closed on a null token, so holding the token holds the requests without any caller
 * learning a new failure mode. The account session itself is untouched — renewal and the
 * acceptance POST still work, which is what makes the hold escapable.
 */
class TermsBearerHoldTest {

    private class FakeTokens(private var access: String?) : AurisAccountTokenProviding {
        override suspend fun accessToken(): String? = access
        override fun peekAccessToken(): String? = access
        override fun refreshToken(): String? = "refresh-1"
        override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
            access = "access-new"
            return access
        }
    }

    private class Reading(initial: Boolean) : TermsOutdatedReading {
        val flow = MutableStateFlow(initial)
        override val outdated = flow
    }

    private fun provider(reading: Reading) = AurisAccountSessionTokenProvider(FakeTokens("access-1"), reading)

    @Test
    fun `an up-to-date account gets its bearer`() = runBlocking {
        val provider = provider(Reading(false))
        assertEquals("access-1", provider.currentToken())
    }

    @Test
    fun `an account that still owes an acceptance gets no bearer`() = runBlocking {
        val provider = provider(Reading(true))
        assertNull(provider.currentToken())
    }

    @Test
    fun `the hold tracks the gate - acceptance lifts it without a new provider`() = runBlocking {
        val reading = Reading(true)
        val provider = provider(reading)
        assertNull(provider.currentToken())
        reading.flow.value = false
        assertEquals("access-1", provider.currentToken())
    }

    @Test
    fun `renewal still works while held - the hold must stay escapable`() = runBlocking {
        val tokens = FakeTokens("access-1")
        val reading = Reading(true)
        val provider = AurisAccountSessionTokenProvider(tokens, reading)
        assertNull(provider.currentToken())
        provider.refreshToken()
        assertEquals("access-new", tokens.accessToken())
        Unit
    }

    @Test
    fun `the fence still reads the stored token while held`() = runBlocking {
        val provider = provider(Reading(true))
        assertEquals("access-1", provider.currentTokenForFence())
    }
}
