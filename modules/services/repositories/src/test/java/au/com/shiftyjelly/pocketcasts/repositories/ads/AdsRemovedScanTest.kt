package au.com.shiftyjelly.pocketcasts.repositories.ads

import java.io.File
import org.junit.Assert.fail
import org.junit.Test

/**
 * Auris shows no ads. The whole Blaze ads client — the promotions feed, the
 * manager, the ad entity and its UI — is gone from the code, so nothing may
 * reintroduce it.
 */
class AdsRemovedScanTest {

    private val repoRoot = File(System.getProperty("user.dir") ?: ".", "../../..").canonicalFile

    @Test
    fun `no blaze ads client code remains in any main source set`() {
        val roots = listOf(
            File(repoRoot, "modules"),
            File(repoRoot, "app/src"),
            File(repoRoot, "automotive/src"),
            File(repoRoot, "tv/src"),
            File(repoRoot, "wear/src"),
        )
        val sources = roots
            .filter { it.isDirectory }
            .flatMap { dir ->
                dir.walkTopDown()
                    .onEnter { it.name != "build" }
                    .filter { it.isDirectory && it.name == "main" }
                    .flatMap { mainDir ->
                        mainDir.walkTopDown()
                            .onEnter { it.name != "build" }
                            .filter { it.isFile && it.extension == "kt" }
                            .toList()
                    }
            }
        if (sources.isEmpty()) {
            fail("No main Kotlin sources found under ${roots.joinToString { it.path }}; the scan would pass vacuously.")
        }
        val banned = listOf(
            Regex("""promotions\.json"""),
            Regex("""BlazeAd"""),
            Regex("""BlazeAds"""),
            Regex("""blaze_ads"""),
            Regex("""AdBanner"""),
            Regex("""AdReport"""),
            Regex("""BANNER_ADS_PLAYER|BANNER_ADS_PODCASTS"""),
            Regex("""banner_ad_player|banner_ad_podcasts"""),
        )
        val offenders = sources
            // AppDatabase.kt carries only Room DDL and schema migrations; the blaze_ads
            // table's create and drop migration statements are schema history, not client code.
            .filterNot { it.path.endsWith("models/db/AppDatabase.kt") }
            .flatMap { file -> file.readLines().mapIndexed { index, line -> file.relativeTo(repoRoot).path + ":" + (index + 1) to line } }
            .filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
        if (offenders.isNotEmpty()) {
            fail(
                "Blaze ads client code is still referenced:\n" +
                    offenders.joinToString("\n") { (where, line) -> "$where: ${line.trim()}" },
            )
        }
    }
}
