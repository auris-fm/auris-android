package au.com.shiftyjelly.pocketcasts.utils.log

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class LogBufferTreeTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var logDir: File

    @Before
    fun setUp() {
        logDir = tempDir.newFolder("logs")
        LogBuffer.setup(logDir.absolutePath)
        Timber.plant(LogBufferTree())
    }

    @After
    fun tearDown() {
        Timber.uprootAll()
    }

    private fun logLines(): List<String> = File(logDir, "debug.log").takeIf { it.exists() }?.readLines().orEmpty()

    @Test
    fun `info and above Timber lines are written to the log file in every build`() {
        Timber.i("turn started %d", 1)
        Timber.w("turn slow %dms", 120)
        Timber.e("turn failed")

        val lines = logLines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("I "))
        assertTrue(lines[0].endsWith("turn started 1"))
        assertTrue(lines[1].startsWith("W "))
        assertTrue(lines[1].endsWith("turn slow 120ms"))
        assertTrue(lines[2].startsWith("E "))
        assertTrue(lines[2].endsWith("turn failed"))
    }

    @Test
    fun `debug and verbose Timber lines are not written to the log file`() {
        Timber.d("verbose detail")
        Timber.v("more detail")

        assertTrue(logLines().isEmpty())
    }

    @Test
    fun `a Timber line with a throwable writes the stack trace below the message`() {
        val error = IllegalStateException("socket closed")
        Timber.e(error, "turn failed")

        val content = logLines().joinToString("\n")
        assertTrue(content.contains("turn failed"))
        assertTrue(content.contains("IllegalStateException: socket closed"))
    }

    @Test
    fun `a LogBuffer line is not written twice by the Timber tree`() {
        LogBuffer.i("Voice", "routing outcome=no_intent")

        val lines = logLines().filter { it.contains("routing outcome=no_intent") }
        assertEquals(1, lines.size)
    }

    @Test
    fun `a LogBuffer debug line is still written to the file once`() {
        LogBuffer.addLog(android.util.Log.DEBUG, "Voice", null, "debug detail")

        val lines = logLines().filter { it.contains("debug detail") }
        assertEquals(1, lines.size)
    }
}
