package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exchanged-token endpoint is gone from the server, and the legacy credential cannot reach
 * it: a source file that names it is a path back to the removed route. This walks every module's
 * production sources from the repo root, so the endpoint cannot reappear in any module.
 */
class NoExchangedTokenEndpointTest {

    @Test
    fun `no production source names the removed auth-token exchange`() {
        // The working directory is the running module's dir; the repo root is three levels up.
        val repoRoot = File(requireNotNull(System.getProperty("user.dir")))
            .resolve("../../..")
            .canonicalFile
        assertTrue("expected to run inside the repo: $repoRoot", File(repoRoot, "settings.gradle.kts").exists())
        val offenders = repoRoot.walkTopDown()
            .onEnter { dir -> dir.name != "build" && dir.name != ".git" }
            .filter { it.isFile && it.path.contains("/src/main/") }
            .filter { it.extension == "kt" || it.extension == "kts" || it.extension == "java" || it.extension == "xml" }
            .filter { it.readText().contains("/api/v1/auth/token") }
            .map { it.relativeTo(repoRoot).path }
            .toList()
        assertTrue(
            "the removed exchange endpoint must not reappear in any src/main: $offenders",
            offenders.isEmpty(),
        )
    }
}
