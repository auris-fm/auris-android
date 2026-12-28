package au.com.shiftyjelly.pocketcasts.servers.sync.auris

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.Header
import retrofit2.http.POST

/**
 * The Auris account routes (docs/specs/accounts.md#routes). Signing in and signing up are one
 * call; the session they return is the one sync, the cloud assistant and voice sharing all use.
 *
 * This service is its own Retrofit, base-pointed at the Auris API host for the build type —
 * never the Pocket Casts sync host the other routes use, and never a MockWebServer-relative
 * default: a wrong base fails the DI-level base test instead of signing nobody in.
 */
interface AurisAccountService {

    @POST("/api/v1/account/email-code")
    suspend fun aurisEmailCode(@Body request: AurisEmailCodeRequest): Response<Unit>

    @POST("/api/v1/account/email")
    suspend fun aurisEmailSignIn(@Body request: AurisEmailSignInRequest): AurisSession

    /** The same call with the status kept, so a wrong code's `401 invalid_code` can be branched on. */
    @POST("/api/v1/account/email")
    suspend fun aurisEmailSignInBlocking(@Body request: AurisEmailSignInRequest): Response<AurisSession>

    @POST("/api/v1/account/google")
    suspend fun aurisGoogleSignIn(@Body request: AurisGoogleSignInRequest): AurisSession

    /**
     * Accept the current terms on behalf of the signed-in account. `200` with a fresh access
     * token, `expires_in` and the account now `terms_current: true` — and no refresh token, so the
     * answer has its own model. The token that was used stays refused until it expires, so the
     * caller must adopt the returned token. `409 terms_outdated` means the shown version is older
     * than the server's.
     */
    @POST("/api/v1/account/terms")
    suspend fun aurisAcceptTerms(
        @Header("Authorization") authorization: String,
        @Body request: AurisTermsRequest,
    ): AurisTermsAcceptance

    @POST("/api/v1/account/refresh")
    suspend fun aurisRefresh(@Body request: AurisRefreshRequest): AurisSession

    @DELETE("/api/v1/account")
    suspend fun aurisDeleteAccount(@Header("Authorization") authorization: String): Response<Unit>
}
