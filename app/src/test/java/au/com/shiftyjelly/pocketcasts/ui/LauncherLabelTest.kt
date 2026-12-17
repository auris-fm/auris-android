package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launcher label is the app's public name: it must be "Auris" in release
 * builds, "Auris Staging" in the debug (staging) build, and "Auris Debug" in
 * debugProd, never the inherited upstream name.
 * The app module has no Robolectric on its unit-test classpath, so this control
 * reads the merged-manifest inputs directly: the manifest must bind the
 * launcher/chooser labels to @string/app_name, and every app_name definition
 * that lands in the build must resolve to the Auris name.
 */
class LauncherLabelTest {

    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").exists() }
        ?: error("repo root not found")

    private fun appNameValue(path: String): String =
        File(repoRoot, path).readLines()
            .first { "name=\"app_name\"" in it }
            .let { Regex(">([^<]+)</string>").find(it)!!.groupValues[1] }

    @Test
    fun `main app_name is Auris`() {
        assertEquals("Auris", appNameValue("app/src/main/res/values/titles.xml"))
    }

    @Test
    fun `localization app_name is Auris`() {
        assertEquals(
            "Auris",
            appNameValue("modules/services/localization/src/main/res/values/strings.xml"),
        )
    }

    @Test
    fun `debug app_name is Auris Staging`() {
        // The debug build type IS the staging variant (build-variants spec): it ships as
        // fm.auris.debug / "Auris Staging", and release must never say "Auris Staging".
        assertEquals("Auris Staging", appNameValue("app/src/debug/res/values/titles.xml"))
    }

    @Test
    fun `debugProd app_name is Auris Debug`() {
        // debugProd is the developer-local variant, not the staging variant: the staging
        // rename covers only the shipped staging build, so it keeps its own label.
        assertEquals("Auris Debug", appNameValue("app/src/debugProd/res/values/titles.xml"))
    }

    @Test
    fun `manifest binds launcher and chooser labels to app_name`() {
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText()
        assertTrue("@string/app_name" in manifest)
        assertFalse(
            "a literal label leaked into the manifest",
            Regex("android:label=\"(?!@string/)").containsMatchIn(manifest),
        )
        assertFalse("upstream name leaked into the manifest", "Pocket Casts" in manifest)
    }
}
