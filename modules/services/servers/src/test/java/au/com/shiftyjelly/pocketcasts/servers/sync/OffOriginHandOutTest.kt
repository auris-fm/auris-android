package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccountService
import au.com.shiftyjelly.pocketcasts.servers.di.InterceptorModule
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import okhttp3.Cache
import au.com.shiftyjelly.pocketcasts.servers.ClientInterceptor
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
 * and a refused header must not reach the wire even as an empty one.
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

    private fun clientWithStripper(): OkHttpClient {
        val stripper = InterceptorModule::class.java.getDeclaredField("refusedBearerStripper").apply {
            isAccessible = true
        }.get(InterceptorModule) as ClientInterceptor
        return OkHttpClient.Builder().addInterceptor(Interceptor { stripper.intercept(it) }).build()
    }

    private fun retrofit(client: OkHttpClient): Retrofit = Retrofit.Builder()
        .baseUrl(server.url("/"))
        .client(client)
        .addConverterFactory(MoshiConverterFactory.create())
        .build()

    private fun syncServiceManager(retrofit: Retrofit): SyncServiceManager =
        SyncServiceManager(
            service = retrofit.create(SyncService::class.java),
            accountService = retrofit.create(AurisAccountService::class.java),
            settings = mock<Settings>(),
            cache = dagger.Lazy { mock<Cache>() },
            appPlatform = AppPlatform.Phone,
        )

    @Test
    fun `a pocket casts host gets no authorization`() {
        val manager = syncServiceManager(retrofit(clientWithStripper()))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        kotlinx.coroutines.runBlocking {
            manager.emailChange("new@example.com", "pw", AccessToken("session-token"))
        }

        val recorded: RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/user/change_email", recorded.path)
        assertNull(
            "the session credential never reaches a Pocket Casts host",
            recorded.getHeader("Authorization"),
        )
    }

    @Test
    fun `a refused hand-out is not even an empty header`() {
        val client = clientWithStripper()
        server.enqueue(MockResponse().setResponseCode(200))

        client.newCall(Request.Builder().url(server.url("/")).header("Authorization", "").build()).execute().close()

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun `a real credential is untouched`() {
        val client = clientWithStripper()
        server.enqueue(MockResponse().setResponseCode(200))

        client.newCall(
            Request.Builder().url(server.url("/")).header("Authorization", "Bearer session-token").build(),
        ).execute().close()

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("Bearer session-token", recorded.getHeader("Authorization"))
    }
}
