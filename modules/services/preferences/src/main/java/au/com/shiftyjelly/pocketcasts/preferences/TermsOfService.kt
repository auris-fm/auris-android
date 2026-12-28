package au.com.shiftyjelly.pocketcasts.preferences

/**
 * The dated Terms of Service version the app shows and sends (docs/specs/accounts.md#accounts):
 * every sign-in carries it as `terms_version`, the updated-terms notice links it, and accepting
 * the notice posts it to `POST /api/v1/account/terms`. It equals the server's committed current
 * value — the newest version on auris.fm/terms — so a terms change is one change touching the
 * website, the server and this constant together (iOS carries the same value).
 */
object TermsOfService {
    const val CURRENT_VERSION = "2027-01-01"

    const val TERMS_URL = "https://auris.fm/terms"
    const val PRIVACY_URL = "https://auris.fm/privacy"
}
