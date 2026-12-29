package au.com.shiftyjelly.pocketcasts.utils.log

/**
 * Replaces the three things that must never leave the device (feedback-and-error-triage.md,
 * What the apps send): a bearer credential, any JWT-shaped string, and any email address. The
 * feedback report runs the log it attaches through this before sending.
 *
 * The JWT shape is deliberate: three base64url parts joined by dots, the third (signature)
 * allowed to be empty for an unsigned JWT, and every non-empty part carrying an uppercase letter
 * or a mix of letters and digits. A real JWT always satisfies this (its header is base64 of JSON,
 * starting `eyJ`); ordinary dotted identifiers such as `au.com.shiftyjelly.pocketcasts` are
 * all-lowercase and version numbers are digits only, so they stay intact.
 */
object DebugLogRedactor {

    private const val REDACTED = "[REDACTED]"

    private val BEARER = Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/-]+=*")

    // A candidate run of base64url parts joined by dots. One greedy pass, no alternation, so
    // redacting a long line stays linear even when it holds no JWT at all.
    private val JWT_RUN = Regex("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]*)*")

    // The lookbehind makes the scan linear: inside a long token only the run's first character
    // can start a match, so the engine does not retry the address body at every position.
    private val EMAIL = Regex(
        "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+",
    )

    /** A package segment is all lowercase letters and a version part all digits; neither is base64url. */
    private fun looksBase64(part: String): Boolean = part.any { it.isUpperCase() } || (part.any { it.isLetter() } && part.any { it.isDigit() })

    fun redact(message: String): String {
        var out = BEARER.replace(message, "Bearer $REDACTED")
        out = JWT_RUN.replace(out) { m -> redactJwtRun(m.value) }
        return EMAIL.replace(out, REDACTED)
    }

    /**
     * Replaces every triple of consecutive parts of a dotted run that is JWT-shaped: three
     * base64url parts joined by dots (the third may be empty), each non-empty part looking
     * base64url. Any other part of the run stays as it is.
     */
    private fun redactJwtRun(run: String): String {
        if ('.' !in run) return run
        val parts = run.split('.')
        return buildString(run.length) {
            var i = 0
            while (i < parts.size) {
                val jwt = i + 2 < parts.size &&
                    parts[i].isJwtPart() &&
                    parts[i + 1].isJwtPart() &&
                    (parts[i + 2].isEmpty() || parts[i + 2].isJwtPart())
                if (jwt) {
                    if (isNotEmpty()) append('.')
                    append(REDACTED)
                    i += 3
                } else {
                    if (isNotEmpty()) append('.')
                    append(parts[i])
                    i++
                }
            }
        }
    }

    private fun String.isJwtPart(): Boolean = isNotEmpty() && looksBase64(this)
}
