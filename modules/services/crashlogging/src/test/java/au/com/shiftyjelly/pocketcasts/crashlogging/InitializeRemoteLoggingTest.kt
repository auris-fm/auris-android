package au.com.shiftyjelly.pocketcasts.crashlogging

import au.com.shiftyjelly.pocketcasts.crashlogging.fakes.FakeCrashLogging
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class InitializeRemoteLoggingTest {

    val crashLogging = FakeCrashLogging()

    private lateinit var sut: InitializeRemoteLogging

    @Before
    fun setUp() {
        sut = InitializeRemoteLogging(crashLogging)
    }

    @Test
    fun `should initialize crash logging`() {
        sut()

        assertTrue(crashLogging.initialized)
    }

    @Test
    fun `should turn client reports off once the SDK is started`() {
        io.sentry.Sentry.getCurrentScopes().options.isSendClientReports = true

        sut()

        assertTrue(io.sentry.Sentry.getCurrentScopes().options.isSendClientReports.not())
    }
}
