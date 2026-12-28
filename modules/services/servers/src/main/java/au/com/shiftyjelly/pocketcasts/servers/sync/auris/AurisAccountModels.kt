package au.com.shiftyjelly.pocketcasts.servers.sync.auris

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

/**
 * The Auris account session contract (docs/specs/accounts.md#routes).
 *
 * One session serves sync, the cloud assistant and voice sharing; the app refreshes it through
 * `POST /api/v1/account/refresh`, never through the Pocket Casts `/user/token` route.
 *
 * Field names are the wire contract and stay `snake_case`; [RefreshToken] and [AccessToken] carry
 * the app's existing no-logging adapters.
 */
@JsonClass(generateAdapter = true)
data class AurisSession(
    @Json(name = "access_token") val accessToken: AccessToken,
    @Json(name = "refresh_token") val refreshToken: RefreshToken,
    @Json(name = "expires_in") val expiresIn: Long,
    @Json(name = "account") val account: AurisAccount,
)

/**
 * The answer to `POST /api/v1/account/terms`: a fresh access token and the account, and
 * deliberately no refresh token — the accept route mints none, so the stored refresh token stays
 * the one live chain (docs/specs/accounts.md#routes).
 */
@JsonClass(generateAdapter = true)
data class AurisTermsAcceptance(
    @Json(name = "access_token") val accessToken: AccessToken,
    @Json(name = "expires_in") val expiresIn: Long,
    @Json(name = "account") val account: AurisAccount,
)

@JsonClass(generateAdapter = true)
data class AurisAccount(
    @Json(name = "id") val id: String,
    @Json(name = "email") val email: String? = null,
    /** Whether the account has accepted the server's current terms; absent on a server before the rule. */
    @Json(name = "terms_current") val termsCurrent: Boolean? = null,
)

/** `POST /api/v1/account/refresh`; the refresh token travels in the body, `grant_type` is gone. */
@JsonClass(generateAdapter = true)
data class AurisRefreshRequest(
    @Json(name = "refresh_token") val refreshToken: RefreshToken,
)

/** `POST /api/v1/account/email`; signing in and signing up are the same call. */
@JsonClass(generateAdapter = true)
data class AurisEmailSignInRequest(
    @Json(name = "email") val email: String,
    @Json(name = "code") val code: String,
    /** The dated version of the Terms the app showed before the sign-in (specs/accounts.md#accounts). */
    @Json(name = "terms_version") val termsVersion: String,
)

/** `POST /api/v1/account/email-code`; always answers 202 and reveals nothing about accounts. */
@JsonClass(generateAdapter = true)
data class AurisEmailCodeRequest(
    @Json(name = "email") val email: String,
)

/** `POST /api/v1/account/google`; the ID token the Credential Manager flow returns. */
@JsonClass(generateAdapter = true)
data class AurisGoogleSignInRequest(
    @Json(name = "id_token") val idToken: String,
    /** The dated version of the Terms the app showed before the sign-in (specs/accounts.md#accounts). */
    @Json(name = "terms_version") val termsVersion: String,
)

/** `POST /api/v1/account/terms`; the dated version the notice showed (specs/accounts.md#accounts). */
@JsonClass(generateAdapter = true)
data class AurisTermsRequest(
    @Json(name = "terms_version") val termsVersion: String,
)

/** An Auris error answer: `{ "error": "<code>" }` (docs/specs/cloud-api.md#conventions). */
@JsonClass(generateAdapter = true)
data class AurisErrorBody(
    @Json(name = "error") val error: String,
)
