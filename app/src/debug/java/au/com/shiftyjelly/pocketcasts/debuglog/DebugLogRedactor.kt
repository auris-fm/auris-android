package au.com.shiftyjelly.pocketcasts.debuglog

/**
 * Replaces the three things that must never leave the device (docs/specs/debug-log-upload.md):
 * a bearer credential, any JWT-shaped string, and any email address. Runs on the SENDER's
 * thread, in addition to the app's existing log redaction — never as a replacement for it.
 *
 * The JWT shape is deliberately conservative: three base64url parts of at least eight
 * characters, each carrying a digit or an uppercase letter. A real JWT always satisfies
 * this (its payload hashes do); ordinary dotted identifiers such as
 * `au.com.shiftyjelly.pocketcasts` are all-lowercase and stay intact.
 */
object DebugLogRedactor {

    private const val REDACTED = "[REDACTED]"

    private val BEARER = Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/-]+=*")

    private val JWT = Regex(
        "[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}",
    ).let { jwt -> jwt to Regex("[0-9A-Z]") }

    private val EMAIL = Regex(
        "[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+",
    )

    /** A part that is all lowercase letters is a package segment, not base64url. */
    private fun looksBase64(part: String): Boolean = part.any { it.isDigit() || it.isUpperCase() }

    fun redact(message: String): String {
        var out = BEARER.replace(message, "Bearer $REDACTED")
        out = JWT.first.replace(out) { m ->
            val parts = m.value.split('.')
            if (parts.all(::looksBase64)) REDACTED else m.value
        }
        return EMAIL.replace(out, REDACTED)
    }
}
