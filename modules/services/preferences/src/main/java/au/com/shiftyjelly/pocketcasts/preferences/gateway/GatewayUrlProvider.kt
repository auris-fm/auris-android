package au.com.shiftyjelly.pocketcasts.preferences.gateway

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/**
 * Resolves the base URLs the app talks to.
 *
 * EVERY POCKET CASTS HOST IS DIRECT. No accessor below consults the gateway; they return
 * their upstream URL. [serverApiUrl] used to be swapped onto the gateway while
 * [isCutoverActive], which was safe only while the gateway relayed unknown routes upstream.
 * It no longer does — it strips client credentials and answers unknown routes itself — so a
 * swapped sync base is a local 404. On a staging build, whose gateway URL has a real default,
 * that showed up as an app that stays signed in and never syncs.
 *
 * [configuredGatewayUrl] and [isCutoverActive] remain because Auris cloud routes
 * (`/api/v1/...`) still resolve through them via CloudConfig.
 */
interface GatewayUrlProvider {
    /** Gateway URL from SharedPreferences override or build default (may be blank). */
    fun configuredGatewayUrl(): String

    /** Local-first kill switch: force direct upstream without reinstall. */
    fun isDirectUpstreamForced(): Boolean

    /** True when gateway URL is configured and kill switch is off. */
    fun isCutoverActive(): Boolean

    fun serverMainUrl(): String
    fun serverApiUrl(): String
    fun serverCacheUrl(): String
    fun serverStaticUrl(): String
    fun serverSharingUrl(): String
    fun serverListUrl(): String
    fun searchApiUrl(): String
    fun webFeedsApiUrl(): String
}
