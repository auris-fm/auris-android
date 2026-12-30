package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider
import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsNeverOutdated

/**
 * A stand-in for the signed-in account, for tests that only need a bearer on the wire.
 *
 * [access] null models no session: the cloud callers must then fail closed rather than dial.
 */
class FakeAurisSession(var access: String?) : AurisAccountTokenProviding {
    var refreshes = 0
        private set

    override suspend fun accessToken(): String? = access

    override fun peekAccessToken(): String? = access

    override fun refreshToken(): String? = "refresh"

    override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
        refreshes++
        return access
    }

    fun asTokenProvider(): AurisAccountSessionTokenProvider = AurisAccountSessionTokenProvider(this, TermsNeverOutdated)
}
