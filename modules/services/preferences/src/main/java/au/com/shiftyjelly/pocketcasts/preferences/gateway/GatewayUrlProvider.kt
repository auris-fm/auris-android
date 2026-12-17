package au.com.shiftyjelly.pocketcasts.preferences.gateway

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/**
 * Resolves the base URLs the app talks to.
 *
 * No Pocket Casts host is routed through the gateway. [configuredGatewayUrl] and
 * [isCutoverActive] remain because Auris cloud routes (`/api/v1/...`) resolve through
 * them via CloudConfig.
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
