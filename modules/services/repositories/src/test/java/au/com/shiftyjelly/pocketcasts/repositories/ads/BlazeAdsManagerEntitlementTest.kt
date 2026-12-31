package au.com.shiftyjelly.pocketcasts.repositories.ads

import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

// Auris shows no ads: the manager must never fetch or emit one, and the
// Pocket Casts promotions feed it used to read is gone from the code.
class BlazeAdsManagerEntitlementTest {

    @Test
    fun `no ad is ever shown, signed out or signed in`() = runTest {
        val manager = BlazeAdsManagerImpl()
        assertNull(manager.findPodcastListAd().first())
        assertNull(manager.findPlayerAd().first())
    }

    @Test
    fun `the promotions feed is gone from the code`() {
        val repoRoot = File(System.getProperty("user.dir") ?: ".", "../../..").canonicalFile
        val roots = listOf(
            File(repoRoot, "modules/features"),
            File(repoRoot, "modules/services"),
            File(repoRoot, "app/src/main"),
        )
        val sources = roots
            .filter { it.isDirectory }
            .flatMap { dir ->
                dir.walkTopDown()
                    .filter { it.isDirectory && it.name == "main" }
                    .flatMap { mainDir -> mainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            }
        val banned = listOf(
            Regex("""promotions\.json"""),
            Regex("""BlazePromotions"""),
            Regex("""getBlazeAds"""),
            Regex("""getBlazePromotions"""),
        )
        val offenders = sources
            .flatMap { file -> file.readLines().mapIndexed { index, line -> file.relativeTo(repoRoot).path + ":" + (index + 1) to line } }
            .filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
        if (offenders.isNotEmpty()) {
            fail(
                "The Pocket Casts promotions feed is still referenced:\n" +
                    offenders.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }
}
