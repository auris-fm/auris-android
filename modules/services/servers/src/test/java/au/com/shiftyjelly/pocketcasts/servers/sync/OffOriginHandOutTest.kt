package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccountService
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailCodeRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisRefreshRequest
import com.squareup.moshi.Moshi
import java.util.concurrent.TimeUnit
import okhttp3.Cache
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

/**
 * The account session's audience is the Auris origins: a Pocket Casts host is never handed the
 * credential (docs/specs/accounts.md). SyncServiceManager's hand-out on a Pocket Casts host adds
 * no Authorization header at all.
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

    private fun syncServiceManager(retrofit: Retrofit): SyncServiceManager = SyncServiceManager(
        service = retrofit.create(SyncService::class.java),
        accountService = retrofit.create(AurisAccountService::class.java),
        settings = mock<Settings>(),
        cache = dagger.Lazy { mock<Cache>() },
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
    fun `a pocket casts host gets no authorization, though every sync method is handed a token`() {
        // SyncServiceManager takes a token on every remaining method (the sync endpoints still live
        // on the Pocket Casts host). It is handed one here; the request that leaves must not carry
        // it, because the bearer is added by the interceptor only for the Auris origin and this
        // client has no such interceptor at all.
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient())
            .addConverterFactory(retrofit2.converter.protobuf.ProtoConverterFactory.create())
            .addConverterFactory(
                MoshiConverterFactory.create(
                    Moshi.Builder()
                        .add(au.com.shiftyjelly.pocketcasts.preferences.AccessToken::class.java, au.com.shiftyjelly.pocketcasts.preferences.AccessToken.Adapter)
                        .build(),
                ),
            )
            .build()
        val manager = SyncServiceManager(
            service = retrofit.create(SyncService::class.java),
            accountService = retrofit.create(AurisAccountService::class.java),
            settings = mock<Settings>(),
            cache = dagger.Lazy { mock<Cache>() },
        )
        // A well-formed but empty protobuf body: the call must succeed so the recorded request
        // is the whole exchange.
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(ByteArray(0))))

        kotlinx.coroutines.runBlocking {
            manager.getStarredEpisodes(AccessToken("session-token"))
        }

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/starred/list", recorded.path)
        assertNull(
            "the session credential never reaches a Pocket Casts host",
            recorded.getHeader("Authorization"),
        )
    }
}
