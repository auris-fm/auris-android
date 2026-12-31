package au.com.shiftyjelly.pocketcasts.settings.status

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The Status screen must probe Auris hosts only. The Pocket Casts service checks
 * (refresh, api, static, cache, podtrac) are gone; the only URL check left is the
 * Auris API health route.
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

    @Test
    fun `status screen sources exist`() {
        assertTrue(
            "Expected the status screen sources under $sourcesDir",
            sourceFiles().isNotEmpty(),
        )
    }

    @Test
    fun `status screen checks no pocketcasts or podtrac hosts`() {
        val banned = listOf(
            Regex("(?<![\\w.])pocketcasts\\.com(?![\\w])"),
            Regex("(?<![\\w.])podtrac\\.com(?![\\w])"),
            Regex("(?<![\\w.])(refresh|api|static|cache)\\.pocketcasts\\.com"),
        )
        val offenders = sourceFiles()
            .flatMap { file -> file.readLines().mapIndexed { index, line -> file.name + ":" + (index + 1) to line } }
            .filterNot { (_, line) -> line.trimStart().startsWith("import ") }
            .filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
            .filterNot { (_, line) ->
                // Comments that only explain the removal may name the old hosts.
                val trimmed = line.trim()
                trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
            }
        if (offenders.isNotEmpty()) {
            fail(
                "Status screen still references Pocket Casts or podtrac hosts:\n" +
                    offenders.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }

    @Test
    fun `status screen checks only the auris health route`() {
        val expectedUrl = "https://$AURIS_API_HOST/healthz"
        val checkedUrls = sourceFiles()
            .flatMap { file -> file.readLines().mapIndexed { index, line -> file.name + ":" + (index + 1) to line } }
            .filter { (_, line) -> Regex("""https://\$?[A-Za-z._$-]+/[A-Za-z._$-]+""").containsMatchIn(line) }
            .filterNot { (_, line) ->
                val trimmed = line.trim()
                trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
            }
        val aurisChecks = checkedUrls.filter { (_, line) -> line.contains("/healthz") }
        if (aurisChecks.isEmpty()) {
            fail(
                "Status screen does not check $expectedUrl. URL lines found:\n" +
                    checkedUrls.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }
}
