package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app ships as Auris, on its own account and its own links.
 *
 * Pocket Casts' web hosts are not ours: an App Link that claims `pocketcasts.com` or
 * `play.pocketcasts.com` hands a Pocket Casts URL to our app, and the shared asset statement
 * told Android to verify that claim against Pocket Casts' assetlinks file. No manifest may
 * ask Android to verify a host either -- we own no verified host today. The version starts
 * at 1.0, and Play only accepts a version code higher than the last one it saw (9475). The
 * release lane adds the CI build number to the code in version.properties, so the base code
 * must stay above 9475 for the sum to stay above it. And the store listing must not carry
 * Pocket Casts' changelog.
 */
class AppLinksAndReleaseMetadataTest {

    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").exists() }
        ?: error("repo root not found")

    private val manifest: String by lazy { File(repoRoot, "app/src/main/AndroidManifest.xml").readText() }

    @Test
    fun `manifest claims no pocketcasts com app link hosts`() {
        assertFalse(
            "pocketcasts.com is a Pocket Casts host, not ours",
            Regex("""android:host="(?:play\.)?pocketcasts\.com"""").containsMatchIn(manifest),
        )
    }

    @Test
    fun `manifest has no pocketcasts com asset statement`() {
        assertFalse(
            "the manifest still binds the pocketcasts.com asset statement",
            "@string/asset_statements" in manifest,
        )
        val strings = File(repoRoot, "app/src/main/res/values/strings.xml")
        assertFalse(
            "the pocketcasts.com assetlinks string is still declared",
            strings.exists() && "pocketcasts.com" in strings.readText(),
        )
    }

    @Test
    fun `no manifest asks Android to verify a link host`() {
        val manifests = repoRoot.walkTopDown()
            .filter { it.isFile && it.path.endsWith("src/main/AndroidManifest.xml") && "build" !in it.path.split(File.separatorChar) }
            .toList()
        assertTrue("no manifests found", manifests.isNotEmpty())
        manifests.forEach { file ->
            assertFalse(
                "${file.relativeTo(repoRoot)} verifies a link host we do not own",
                "autoVerify" in file.readText(),
            )
        }
    }

    @Test
    fun `auris starts at version 1_0 with a version code above 9475`() {
        val version = File(repoRoot, "version.properties").readLines()
            .filter { '=' in it }
            .associate { line -> line.substringBefore('=').trim() to line.substringAfter('=').trim() }
        assertEquals("1.0", version["versionName"])
        assertTrue(
            "base ${version["versionCode"]} plus a build number must stay above 9475",
            (version["versionCode"]?.toIntOrNull() ?: 0) >= 9475,
        )
    }

    @Test
    fun `store release notes are Auris, not the Pocket Casts changelog`() {
        val notes = File(repoRoot, "metadata/release_notes.txt").readText()
        assertTrue("release notes are empty", notes.isNotBlank())
        assertFalse("Pocket Casts changelog leaked into the release notes", "Bug Fixes" in notes)
        assertFalse("Pocket Casts changelog leaked into the release notes", "pocket-casts-android" in notes)
    }
}
