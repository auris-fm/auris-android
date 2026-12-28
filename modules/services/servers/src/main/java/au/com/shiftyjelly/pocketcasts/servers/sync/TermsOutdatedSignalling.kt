package au.com.shiftyjelly.pocketcasts.servers.sync

/**
 * The app's answer to the server's terms_outdated refusal (docs/specs/accounts.md#accounts).
 * Defined here so network code can raise it without depending on the repositories layer, which
 * binds it to the terms acceptance gate.
 */
fun interface TermsOutdatedSignalling {
    fun onTermsOutdated()
}
