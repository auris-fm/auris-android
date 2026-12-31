package au.com.shiftyjelly.pocketcasts.models.db

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Every schema step from 1 up to [AppDatabase]'s version must be registered in
 * [AppDatabase.addMigrations] (or be an auto-migration). A migration that is
 * declared but never added to the builder compiles fine and passes an androidTest
 * that hands it in by hand, but every existing install crashes on upgrade.
 */
class AppDatabaseMigrationsCoverVersionTest {

    // Gradle runs the test with the module directory as cwd; walk up until the repo root.
    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir") ?: ".").canonicalFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").exists() }
        ?: error("cannot locate the repo root from ${System.getProperty("user.dir")}")

    private val source: File = File(repoRoot, "modules/services/model/src/main/java/au/com/shiftyjelly/pocketcasts/models/db/AppDatabase.kt")
        .also { assertTrue("AppDatabase.kt not found at ${it.path}", it.isFile) }

    @Test
    fun `every schema step to the current version is registered`() {
        val text = source.readText()
        val version = Regex("""\bversion = (\d+)""").find(text)?.groupValues?.get(1)?.toInt()
            ?: error("No database version found in $source")
        val start = text.indexOf("fun addMigrations(")
        val end = text.indexOf("private fun addMigration(", start)
        assertTrue("addMigrations not found in $source", start >= 0 && end > start)
        val block = text.substring(start, end)

        val steps = mutableSetOf<Pair<Int, Int>>()
        Regex("""addMigration\((\d+),\s*(\d+)\)""").findAll(block).forEach {
            steps += it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
        Regex("""MIGRATION_(\d+)_(\d+)""").findAll(block).forEach {
            steps += it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
        val autoMigrations = text.substringAfter("autoMigrations = [").substringBefore("]", "")
        Regex("""from = (\d+),\s*to = (\d+)""").findAll(autoMigrations).forEach {
            steps += it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }

        val missing = (1 until version).filter { (it to it + 1) !in steps }
        if (missing.isNotEmpty()) {
            fail(
                "Database version is $version but these steps are not in addMigrations: " +
                    missing.joinToString { "$it->${it + 1}" },
            )
        }
    }
}
