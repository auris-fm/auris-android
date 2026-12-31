package au.com.shiftyjelly.pocketcasts.settings.status

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The Status screen must probe Auris hosts only. The Pocket Casts service checks
 * (refresh, api, static, cache, podtrac) are gone; the only host it contacts is
 * the build's own Auris API base, via the health route.
 */
class StatusScreenHostsTest {

    private val sourcesDir = File(
        System.getProperty("user.dir") ?: ".",
        "src/main/java/au/com/shiftyjelly/pocketcasts/settings/status",
    )

    private fun sourceFiles(): List<File> = sourcesDir
        .takeIf { it.isDirectory }
        ?.walkTopDown()
        ?.filter { it.isFile && it.extension == "kt" }
        ?.toList()
        .orEmpty()

    /** Code lines only: comments may name the removed hosts to explain the removal. */
    private fun codeLines(): List<Pair<String, String>> = sourceFiles()
        .flatMap { file -> file.readLines().mapIndexed { index, line -> file.name + ":" + (index + 1) to line } }
        .filterNot { (_, line) ->
            val trimmed = line.trim()
            trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*") ||
                trimmed.startsWith("import ") || trimmed.startsWith("package ")
        }

    @Test
    fun `status screen sources exist`() {
        assertTrue(
            "Expected the status screen sources under $sourcesDir",
            sourceFiles().isNotEmpty(),
        )
    }

    @Test
    fun `status screen names no pocketcasts or podtrac host`() {
        val banned = listOf(
            // Trailing boundary so the compose module's package (pocketcasts.compose) is not caught.
            Regex("""pocketcasts\.(com|net)(?![\w.])"""),
            Regex("""podtrac\.com"""),
        )
        val offenders = codeLines()
            .filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
        if (offenders.isNotEmpty()) {
            fail(
                "Status screen still references Pocket Casts or podtrac hosts:\n" +
                    offenders.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }

    /** The one line that parses the base to show its host name in the ad-blocker help text. */
    private fun isHostDisplayLine(line: String): Boolean = Regex("""Uri\.parse\(BuildConfig\.AURIS_ACCOUNT_BASE_URL\)\.host""").containsMatchIn(line) &&
        !line.contains("+") &&
        !line.contains("Urls(")

    @Test
    fun `status screen contacts only the auris health route`() {
        val urlLines = codeLines()
            .filter { (_, line) -> Regex("""https?://""").containsMatchIn(line) }
        val offenders = urlLines.filterNot { (_, line) -> line.contains("/healthz") }
        if (offenders.isNotEmpty()) {
            fail(
                "Status screen contacts something other than the Auris health route:\n" +
                    offenders.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
        // The probe URL is built by interpolating the API base, so it carries no
        // literal scheme. Every code line that uses the API base or builds a Urls
        // check must be the health route; the one display line that parses the base
        // for its host name is exempt.
        val hostLines = codeLines().filter { (_, line) ->
            line.contains("AURIS_ACCOUNT_BASE_URL") || (Regex("""\bUrls\(""").containsMatchIn(line) && !line.contains("data class Urls("))
        }
        val strayHostLines = hostLines.filterNot { (_, line) ->
            line.contains("/healthz") || isHostDisplayLine(line)
        }
        if (strayHostLines.isNotEmpty()) {
            fail(
                "Status screen uses the Auris base outside the health route:\n" +
                    strayHostLines.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
        val healthChecks = codeLines().filter { (_, line) -> line.contains("/healthz") }
        if (healthChecks.isEmpty()) {
            fail("Status screen no longer checks the Auris health route (/healthz).")
        }
    }
}
