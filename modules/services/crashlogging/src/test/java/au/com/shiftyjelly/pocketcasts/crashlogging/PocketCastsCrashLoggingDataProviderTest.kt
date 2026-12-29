package au.com.shiftyjelly.pocketcasts.crashlogging

import app.cash.turbine.test
import au.com.shiftyjelly.pocketcasts.crashlogging.PocketCastsCrashLoggingDataProvider.Companion.GLOBAL_TAG_APP_PLATFORM
import au.com.shiftyjelly.pocketcasts.crashlogging.PocketCastsCrashLoggingDataProvider.Companion.GLOBAL_TAG_INSTALL_SOURCE
import au.com.shiftyjelly.pocketcasts.crashlogging.fakes.FakeBuildDataProvider
import au.com.shiftyjelly.pocketcasts.crashlogging.fakes.FakeCrashReportPermissionCheck
import au.com.shiftyjelly.pocketcasts.crashlogging.fakes.FakeObserveUser
import com.automattic.android.tracks.crashlogging.CrashLoggingUser
import com.automattic.android.tracks.crashlogging.ErrorSampling
import com.automattic.android.tracks.crashlogging.EventLevel
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class PocketCastsCrashLoggingDataProviderTest {

    private lateinit var sut: PocketCastsCrashLoggingDataProvider
    private val fakeBuildDataProvider = FakeBuildDataProvider()
    private val fakeObserveUser = FakeObserveUser()

    @Before
    fun setUp() {
        sut = createSut()
    }

    private fun createSut() = PocketCastsCrashLoggingDataProvider(
        fakeObserveUser,
        FakeCrashReportPermissionCheck(),
        fakeBuildDataProvider,
        localeProvider = { null },
    )

    @Test
    fun `the release configuration reports the production Sentry environment`() {
        assertEquals("production", PocketCastsCrashLoggingDataProvider.sentryEnvironment("release"))
    }

    @Test
    fun `the staging build reports staging and the other build types development`() {
        assertEquals("staging", PocketCastsCrashLoggingDataProvider.sentryEnvironment("debug"))
        assertEquals("development", PocketCastsCrashLoggingDataProvider.sentryEnvironment("debugProd"))
        assertEquals("development", PocketCastsCrashLoggingDataProvider.sentryEnvironment("prototype"))
    }

    @Test
    fun `should provide specific error sampling for mobile platform`() {
        fakeBuildDataProvider.buildPlatform = "mobile"

        assertEquals(
            ErrorSampling.Enabled(0.3),
            sut.errorSampling,
        )
    }

    @Test
    fun `should disable error sampling for other platforms`() {
        val notMobilePlatforms = listOf("automotive", "watch")

        notMobilePlatforms.forEach { build ->
            fakeBuildDataProvider.buildPlatform = build

            assertEquals(ErrorSampling.Disabled, sut.errorSampling)
        }
    }

    @Test
    fun `should attach platform tag`() {
        fakeBuildDataProvider.buildPlatform = "mobile"

        runBlocking {
            assertEquals(
                sut.applicationContextProvider.last()[GLOBAL_TAG_APP_PLATFORM],
                "mobile",
            )
        }
    }

    @Test
    fun `should attach install source tag when available`() = runTest {
        fakeBuildDataProvider.installSource = "amazon_appstore"

        assertEquals(
            "amazon_appstore",
            createSut().applicationContextProvider.last()[GLOBAL_TAG_INSTALL_SOURCE],
        )
    }

    @Test
    fun `should not attach install source tag when unavailable`() = runTest {
        fakeBuildDataProvider.installSource = null

        assertFalse(createSut().applicationContextProvider.last().containsKey(GLOBAL_TAG_INSTALL_SOURCE))
    }

    @Test
    fun `should provide the account id as the Sentry user id only`() = runTest {
        fakeObserveUser.emitUser(User("5a1c2e7d-account"))

        sut.user.test {
            assertEquals(CrashLoggingUser(userID = "5a1c2e7d-account", email = null, username = null), expectMostRecentItem())
        }
    }

    @Test
    fun `should provide null if user is unavailable`() = runTest {
        sut.user.test {
            assertEquals(null, expectMostRecentItem())
        }
    }

    @Test
    fun `an error event carries no log uuid or other extra`() {
        // The attached log on a feedback report is the only way app logs leave the device; an
        // error event no longer points at an uploaded log.
        assertTrue(sut.extraKnownKeys().isEmpty())
        assertTrue(sut.provideExtrasForEvent(emptyMap(), EventLevel.FATAL).isEmpty())
    }
}
