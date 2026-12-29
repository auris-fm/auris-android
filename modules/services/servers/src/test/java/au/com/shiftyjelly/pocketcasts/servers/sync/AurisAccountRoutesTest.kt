package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.BuildConfig
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccountService
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailSignInRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisGoogleSignInRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisRefreshRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisTermsRequest
import com.squareup.moshi.Moshi
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/**
 * The session routes the app must reach on the Auris API host (specs/accounts.md#routes,
 * specs/cloud-api.md#conventions).
 *
 * These pin the boundary between app and server, so the bodies and paths here are the contract:
 * a change that keeps the app compiling but moves a route or renames a field fails here instead of on
 * a device.
 */
class AurisAccountRoutesTest {
    private lateinit var server: MockWebServer
    private lateinit var service: AurisAccountService

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // The app's own adapters: the token wrappers are the ones production uses, so a field
        // that only "parse" through reflection would fail here.
        val moshi = Moshi.Builder()
            .add(AccessToken::class.java, AccessToken.Adapter)
            .add(RefreshToken::class.java, RefreshToken.Adapter)
            .build()
        service = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .callFactory(OkHttpClient())
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(AurisAccountService::class.java)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun sessionResponse(termsCurrent: Boolean? = true): String {
        val accountFields = buildString {
            append("\"id\": \"6f1a3f8e-1c56-4f3d-9d6f-30e1b0f0f5b1\", \"email\": \"person@example.com\"")
            if (termsCurrent != null) append(", \"terms_current\": $termsCurrent")
        }
        return """
        {
          "access_token": "access-1",
          "refresh_token": "refresh-2",
          "expires_in": 900,
          "account": { $accountFields }
        }
        """.trimIndent()
    }

    @Test
    fun `refresh goes to the account refresh route, not the legacy token route`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        service.aurisRefresh(AurisRefreshRequest(refreshToken = RefreshToken("refresh-2")))

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/v1/account/refresh", recorded.path)
        val body = recorded.body.readUtf8()
        assertTrue("the refresh token travels in the body: $body", body.contains("\"refresh_token\":\"refresh-2\""))
        assertTrue("no legacy grant_type field: $body", !body.contains("grant_type"))
    }

    @Test
    fun `google sign-in goes to the account google route with the id token`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        service.aurisGoogleSignIn(AurisGoogleSignInRequest(idToken = "google-id-token", termsVersion = "2027-01-01"))

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/v1/account/google", recorded.path)
        val body = recorded.body.readUtf8()
        assertTrue("the id token travels in the body: $body", body.contains("\"id_token\":\"google-id-token\""))
    }

    @Test
    fun `the email code sign-in route sends the code and returns the session`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        service.aurisEmailSignIn(AurisEmailSignInRequest(email = "person@example.com", code = "123456", termsVersion = "2027-01-01"))

        val recorded = server.takeRequest()
        assertEquals("/api/v1/account/email", recorded.path)
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"email\":\"person@example.com\""))
        assertTrue(body.contains("\"code\":\"123456\""))
    }

    @Test
    fun `the email sign-in carries the dated terms version the app showed`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        service.aurisEmailSignIn(AurisEmailSignInRequest(email = "person@example.com", code = "123456", termsVersion = "2027-01-01"))

        val body = server.takeRequest().body.readUtf8()
        assertTrue("the dated version the app showed travels as terms_version: $body", body.contains("\"terms_version\":\"2027-01-01\""))
    }

    @Test
    fun `the google sign-in carries the dated terms version the app showed`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        service.aurisGoogleSignIn(AurisGoogleSignInRequest(idToken = "google-id-token", termsVersion = "2027-01-01"))

        val body = server.takeRequest().body.readUtf8()
        assertTrue("the dated version the app showed travels as terms_version: $body", body.contains("\"terms_version\":\"2027-01-01\""))
    }

    @Test
    fun `the session's terms_current is read when the server answers it and absent otherwise`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse(termsCurrent = false)),
        )
        val stale = service.aurisEmailSignIn(AurisEmailSignInRequest(email = "person@example.com", code = "123456", termsVersion = "2027-01-01"))
        assertEquals("an account on older terms reads terms_current false", false, stale.account.termsCurrent)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse(termsCurrent = null)),
        )
        val withoutField = service.aurisEmailSignIn(AurisEmailSignInRequest(email = "person@example.com", code = "123456", termsVersion = "2027-01-01"))
        assertEquals("a server without the field reads as unset, not as current", null, withoutField.account.termsCurrent)
    }

    @Test
    fun `accepting terms carries the session bearer and answers a current session`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        val session = service.aurisAcceptTerms(authorization = "Bearer access-9", request = AurisTermsRequest(termsVersion = "2027-01-01"))

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/v1/account/terms", recorded.path)
        assertEquals("the route is an account route: it carries the session bearer", "Bearer access-9", recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue("the accepted version travels as terms_version: $body", body.contains("\"terms_version\":\"2027-01-01\""))
        assertEquals("acceptance answers a session", "access-1", session.accessToken.value)
    }

    @Test
    fun `the session answer yields both tokens and the account it belongs to`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(sessionResponse()),
        )

        val session = service.aurisRefresh(AurisRefreshRequest(refreshToken = RefreshToken("refresh-2")))

        assertEquals("access-1", session.accessToken.value)
        assertEquals("refresh-2", session.refreshToken.value)
        assertEquals("6f1a3f8e-1c56-4f3d-9d6f-30e1b0f0f5b1", session.account.id)
        assertEquals("person@example.com", session.account.email)
    }

    @Test
    fun `a wrong email code answers 401 with its error code`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"invalid_code"}"""),
        )

        val response = service.aurisEmailSignInBlocking(AurisEmailSignInRequest(email = "person@example.com", code = "000000", termsVersion = "2027-01-01"))

        assertEquals(401, response.code())
        val error = response.errorBody()?.string().orEmpty()
        assertTrue("the error is {\"error\":\"code\"}: $error", error.contains("\"invalid_code\""))
    }

    @Test
    fun `the provided account base is the Auris host this build's origins carry`() {
        // The DI provider resolves BuildConfig.AURIS_ACCOUNT_BASE_URL; the bearer attaches only
        // if the token interceptor's origin list carries that host. Resolved here from the REAL
        // generated fields, so the build-type wiring itself is under test.
        val base = BuildConfig.AURIS_ACCOUNT_BASE_URL.trimEnd('/')
        assertTrue("the account base must be https: $base", base.startsWith("https://"))
        val origins = BuildConfig.AURIS_TOKEN_ORIGINS.split(",").map(String::trim)
        assertTrue(
            "the token interceptor must cover the account base: $base vs $origins",
            origins.contains(base),
        )
    }

    @Test
    fun `the token origins list only the Auris origins, exactly`() {
        // The files/subscription/password endpoints were removed because they carried our bearer
        // to api.pocketcasts.com. The only way a host receives the bearer is this build list, so
        // it is compared exactly: any other host (api.pocketcasts.net, pca.st, a look-alike) is a
        // leak, and a substring check would not see it.
        val origins = BuildConfig.AURIS_TOKEN_ORIGINS.split(",").map(String::trim).filter(String::isNotEmpty)
        val allowed = setOf("https://api.auris.fm", "https://api-staging.auris.fm")
        assertTrue("unexpected token origins: $origins", origins.all { it in allowed })
    }
}
