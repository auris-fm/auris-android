package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Translations stay in the repo. The release process must not pull them from
 * Automattic's GlotPress project: a pull would overwrite our locale files with
 * upstream strings and undo the app-name renames.
 */
class GlotPressPullRemovedTest {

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
        "fastlane/Fastfile",
        "AGENTS.md",
        "CONTRIBUTING.md",
        "docs/translations.md",
        ".buildkite/release-pipelines/download-translations.yml",
    ).map { File(repoRoot, it) }

    @Test
    fun `the translation pull is gone from fastlane and the release pipeline`() {
        val fastfile = File(repoRoot, "fastlane/Fastfile")
        assertTrue("Missing ${fastfile.path}", fastfile.isFile)
        val banned = listOf(
            Regex("""GLOTPRESS_APP_STRINGS_PROJECT_URL"""),
            Regex("""android_download_translations"""),
            Regex("""lane\s+:download_translations"""),
            Regex("""skip_translations_download"""),
            Regex("""translate\.wordpress\.com/projects/pocket-casts"""),
        )
        val hits = fastfile.readLines()
            .mapIndexed { index, line -> "fastlane/Fastfile:${index + 1}" to line }
            .filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
        if (hits.isNotEmpty()) {
            fail(
                "The GlotPress translation pull is back in the Fastfile:\n" +
                    hits.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }

    @Test
    fun `no release pipeline runs a translation download`() {
        val pipelines = File(repoRoot, ".buildkite/release-pipelines")
        assertTrue("Missing ${pipelines.path}", pipelines.isDirectory)
        val hits = pipelines.walkTopDown()
            .filter { it.isFile }
            .flatMap { file -> file.readLines().mapIndexed { index, line -> file.relativeTo(repoRoot).path + ":" + (index + 1) to line } }
            .filter { (_, line) -> line.contains("download_translations") }
            .toList()
        if (hits.isNotEmpty()) {
            fail(
                "A release pipeline still runs the translation download:\n" +
                    hits.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
        val downloadPipeline = File(pipelines, "download-translations.yml")
        if (downloadPipeline.exists()) {
            fail("The download-translations release pipeline should be gone: ${downloadPipeline.path}")
        }
    }

    @Test
    fun `the docs say translations stay in the repo`() {
        scanned.filter { it.isFile && it.extension != "yml" }.forEach { file ->
            assertTrue("Missing ${file.path}", file.isFile)
            val text = file.readText()
            if (Regex("""pulled automatically""").containsMatchIn(text) ||
                Regex("""translate\.wordpress\.com/projects/pocket-casts""").containsMatchIn(text)
            ) {
                fail("${file.relativeTo(repoRoot).path} still describes the GlotPress translation pull")
            }
        }
    }
}
