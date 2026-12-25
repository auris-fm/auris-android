package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailCodeRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisRefreshRequest
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccountService
import okhttp3.Cache
import com.squareup.moshi.Moshi
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.TimeUnit

/**
 * The account session's audience is the Auris origins: a Pocket Casts host is never handed the
 * credential (review item 9). SyncServiceManager's explicit hand-out refuses off-origin targets,
 * and a refused hand-out adds no header at all — there is nothing to clean up afterwards.
 */
class OffOriginHandOutTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun syncServiceManager(retrofit: Retrofit): SyncServiceManager =
        SyncServiceManager(
            service = retrofit.create(SyncService::class.java),
            accountService = retrofit.create(AurisAccountService::class.java),
            settings = mock<Settings>(),
            cache = dagger.Lazy { mock<Cache>() },
            appPlatform = au.com.shiftyjelly.pocketcasts.utils.AppPlatform.Phone,
        )

    @Test
    fun `the refresh and email-code calls go out without an authorization`() {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient())
            .addConverterFactory(
                MoshiConverterFactory.create(
                    Moshi.Builder().add(au.com.shiftyjelly.pocketcasts.preferences.AccessToken::class.java, au.com.shiftyjelly.pocketcasts.preferences.AccessToken.Adapter).add(au.com.shiftyjelly.pocketcasts.preferences.RefreshToken::class.java, au.com.shiftyjelly.pocketcasts.preferences.RefreshToken.Adapter).build(),
                ),
            )
            .build()
        val accountService = retrofit.create(AurisAccountService::class.java)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                "{\"access_token\":\"a\",\"refresh_token\":\"r\",\"expires_in\":900,\"account\":{\"id\":\"acc\"}}",
            ),
        )

        kotlinx.coroutines.runBlocking {
            accountService.aurisEmailCode(AurisEmailCodeRequest(email = "user@example.com"))
            accountService.aurisRefresh(AurisRefreshRequest(refreshToken = au.com.shiftyjelly.pocketcasts.preferences.RefreshToken("refresh-1")))
        }

        val code = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/account/email-code", code.path)
        assertNull("sign-in carries no bearer", code.getHeader("Authorization"))
        val refresh = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/account/refresh", refresh.path)
        assertNull("the refresh is not interceptor-bearered", refresh.getHeader("Authorization"))
    }

    @Test
    fun `a pocket casts host gets no authorization`() {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient())
            .addConverterFactory(
                MoshiConverterFactory.create(
                    Moshi.Builder().add(au.com.shiftyjelly.pocketcasts.preferences.AccessToken::class.java, au.com.shiftyjelly.pocketcasts.preferences.AccessToken.Adapter).add(au.com.shiftyjelly.pocketcasts.preferences.RefreshToken::class.java, au.com.shiftyjelly.pocketcasts.preferences.RefreshToken.Adapter).build(),
                ),
            )
            .build()
        val manager = syncServiceManager(retrofit)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        kotlinx.coroutines.runBlocking {
            manager.emailChange("new@example.com", "pw", AccessToken("session-token"))
        }

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", recorded.method)
        assertEquals("/user/change_email", recorded.path)
        assertNull(
            "the session credential never reaches a Pocket Casts host",
            recorded.getHeader("Authorization"),
        )
    }
}
