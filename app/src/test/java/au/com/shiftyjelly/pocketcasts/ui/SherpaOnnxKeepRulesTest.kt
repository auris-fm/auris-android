package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sherpa-onnx JNI library reads the Kotlin config classes' fields by name
 * (`GetFieldID` for `decodingMethod` and friends) in `OfflineRecognizer.newFromFile`.
 * Release builds are minified, and without a keep rule R8 renames those fields, so
 * recognition init fails with "Failed to get field ID for decodingMethod" and voice
 * control falls back to the built-in microphone (sentry 7932590454). This control
 * fails if the keep rule leaves the release rules.
 */
class SherpaOnnxKeepRulesTest {

    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").exists() }
        ?: error("repo root not found")

    private val releaseRules: String by lazy {
        val file = File(repoRoot, "proguard-rules.pro")
        assertTrue("proguard-rules.pro not found at ${file.absolutePath}", file.exists())
        file.readText()
    }

    @Test
    fun `the sherpa-onnx JNI package is kept from renaming in release builds`() {
        // A commented-out rule is the most plausible regression, so ignore '#' lines.
        val keptByName = Regex("""-keep\s+(?:[^\n]*\s)?class\s+com\.k2fsa\.sherpa\.onnx\.\*\*""")
            .containsMatchIn(releaseRules.lineSequence().filterNot { it.trimStart().startsWith("#") }.joinToString("\n"))
        assertTrue(
            "no -keep rule for com.k2fsa.sherpa.onnx.** — R8 will rename the config fields the JNI reads by name",
            keptByName,
        )
    }
}
