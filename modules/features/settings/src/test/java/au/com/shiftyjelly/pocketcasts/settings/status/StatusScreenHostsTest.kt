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

    private val localizationResDir = File(
        System.getProperty("user.dir") ?: ".",
        "../../services/localization/src/main/res",
    ).canonicalFile

    @Test
    fun `the status strings name only what the health probe stands for`() {
        assertTrue(
            "Expected the localization res dir at $localizationResDir",
            localizationResDir.isDirectory,
        )
        val localeDirs = localizationResDir.listFiles { f -> f.isDirectory && f.name.startsWith("values") }.orEmpty()
            .sortedBy { it.name }
        assertTrue("Expected locale dirs under $localizationResDir", localeDirs.size > 15)

        // The old Pocket Casts sync blurb still described a sync service we no
        // longer call; the status screen shows the Auris service behind /healthz.
        val retiredKeys = listOf("settings_status_service_account_summary_2")
        val offenders = localeDirs.flatMap { dir ->
            val strings = File(dir, "strings.xml").takeIf { it.isFile }?.readText().orEmpty()
            retiredKeys.filter { strings.contains("name=\"$it\"") }.map { "${dir.name}/strings.xml: $it" }
        }
        if (offenders.isNotEmpty()) {
            fail(
                "Retired Pocket Casts status strings are still in the locale files:\n" +
                    offenders.joinToString("\n"),
            )
        }

        val english = File(localizationResDir, "values/strings.xml").readText()
        val summary = Regex("""<string name="settings_status_service_account_summary_3">([^<]*)</string>""")
            .find(english)?.groupValues?.get(1)
        if (summary == null) {
            fail("Missing settings_status_service_account_summary_3 in values/strings.xml")
            return
        }
        val banned = listOf("episode progress", "podcasts you follow", "playlists")
        banned.filter { summary.contains(it, ignoreCase = true) }.forEach {
            fail("Status summary still claims Pocket Casts sync: \"$summary\" (contains \"$it\")")
        }
        assertTrue(
            "Status summary should name Auris: \"$summary\"",
            summary.contains("Auris", ignoreCase = true),
        )
    }
}
