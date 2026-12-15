package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider
import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding

/**
 * A stand-in for the signed-in account, for tests that only need a bearer on the wire.
 *
 * [access] null models no session: the cloud callers must then fail closed rather than dial.
 */
class FakeAurisSession(var access: String?) : AurisAccountTokenProviding {
    var refreshes = 0
        private set
    var invalidations = 0
        private set

    override suspend fun accessToken(): String? = access

    override fun refreshToken(): String? = "refresh"

    override suspend fun refreshAccessToken(): String? {
        refreshes++
        return access
    }

    override suspend fun invalidate() {
        invalidations++
    }

    fun asTokenProvider(): AurisAccountSessionTokenProvider = AurisAccountSessionTokenProvider(this)
}
