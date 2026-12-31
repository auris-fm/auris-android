package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The build must not resolve anything from the Automattic measure-builds plugin
 * or the repository that hosted it. The plugin's only consumer was a build-metrics
 * reporter that ran disabled by default; the whole `com.automattic.android` group
 * repo entry is gone with it.
 */
class BuildScriptMeasureBuildsRemovedTest {

    // Gradle runs tests with the module directory as cwd; a run from the repo root is fine too.
    private val repoRoot: File = File(System.getProperty("user.dir") ?: ".").canonicalFile.let { cwd ->
        if (File(cwd, "settings.gradle.kts").exists()) {
            cwd
        } else {
            requireNotNull(cwd.parentFile) { "cannot locate the repo root from $cwd" }.also {
                require(File(it, "settings.gradle.kts").exists()) { "cannot locate the repo root from $cwd" }
            }
        }
    }

    private val scanned = listOf(
        "settings.gradle.kts",
        "build.gradle.kts",
        "dependencies.gradle.kts",
        "gradle/libs.versions.toml",
        ".github/dependabot.yml",
    ).map { File(repoRoot, it) }

    @Test
    fun `build scripts exist`() {
        scanned.forEach { assertTrue("Missing ${it.path}", it.isFile) }
    }

    @Test
    fun `no build script references the measure builds plugin or its repo`() {
        val banned = listOf(
            Regex("""measure[.-]?builds""", RegexOption.IGNORE_CASE),
            Regex("""com\.automattic\.android"""),
            Regex("""appsMetricsToken"""),
            Regex("""InternalA8cCiReporter"""),
            Regex("""SlowSlowTasksMetricsReporter"""),
            Regex("""RemoteBuildCacheMetricsReporter"""),
        )
        val offenders = scanned
            .flatMap { file -> file.readLines().mapIndexed { index, line -> file.name + ":" + (index + 1) to line } }
            .filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
        if (offenders.isNotEmpty()) {
            fail(
                "Build scripts still reference the Automattic measure-builds plugin or its repository:\n" +
                    offenders.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }
}
