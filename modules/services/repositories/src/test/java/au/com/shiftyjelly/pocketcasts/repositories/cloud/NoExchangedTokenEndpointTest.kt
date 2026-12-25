package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exchanged-token endpoint is gone from the server, and the legacy credential cannot reach
 * it: a source file that names it is a path back to the removed route. This walks this module's
 * production sources (the working directory is the module dir under Gradle's unit-test runner).
 */
class NoExchangedTokenEndpointTest {

    @Test
    fun `no production source names the removed auth-token exchange`() {
        val moduleDir = File(requireNotNull(System.getProperty("user.dir")))
        assertTrue("expected to run in the module dir: $moduleDir", File(moduleDir, "src/main").exists())
        val offenders = moduleDir.resolve("src/main").walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "kts" || it.extension == "java" || it.extension == "xml") }
            .filter { it.readText().contains("/api/v1/auth/token") }
            .map { it.relativeTo(moduleDir).path }
            .toList()
        assertTrue(
            "the removed exchange endpoint must not reappear in src/main: $offenders",
            offenders.isEmpty(),
        )
    }
}
