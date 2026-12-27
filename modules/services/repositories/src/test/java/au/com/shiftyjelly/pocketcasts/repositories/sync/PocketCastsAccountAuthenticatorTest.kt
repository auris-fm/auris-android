package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.NetworkErrorException
import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.os.BundleCompat
import au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.servers.di.NetworkModule
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import com.automattic.eventhorizon.EventHorizon
import dagger.Lazy
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import retrofit2.create

/** Stands in for the sign in screen each app supplies, so the test does not depend on a real activity. */
private class SignInActivity : Activity()

@RunWith(RobolectricTestRunner::class)
class PocketCastsAccountAuthenticatorTest {
    // A fixed AES key for the refresh-token wrapper: the stub account holds a wrapped token.
    private val testKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private lateinit var context: Context
    private lateinit var mockWebServer: MockWebServer
    private lateinit var account: Account
    private lateinit var authenticator: PocketCastsAccountAuthenticator

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()

        mockWebServer = MockWebServer()
        mockWebServer.start()

        val module = NetworkModule()
        val moshi = module.provideMoshi()

        val retrofit = module.provideRetrofitBuilder(moshi, Dispatcher())
            .baseUrl(mockWebServer.url("/"))
            .client(OkHttpClient())
            .build()

        val okhttpCache = Cache(File(context.cacheDir.absolutePath, "HttpCache"), (10 * 1024 * 1024).toLong())

        account = Account("support@pocketcasts.com", AccountConstants.ACCOUNT_TYPE)
        val accountManager = mock<AccountManager> {
            on { getAccountsByType(AccountConstants.ACCOUNT_TYPE) } doReturn arrayOf(account)
            on { getPassword(account) } doReturn RefreshTokenWrapper { testKey }.wrap("refresh_token")
            on { getUserData(account, AccountConstants.SIGN_IN_TYPE_KEY) } doReturn AccountConstants.SignInType.Tokens.value
        }
        val tokenErrorNotification = mock<TokenErrorNotification>()
        val syncAccountManager = SyncAccountManagerImpl(tokenErrorNotification, accountManager, refreshTokenWrapper = RefreshTokenWrapper { testKey })
        val syncServiceManager = SyncServiceManager(retrofit.create(), retrofit.create(), mock(), Lazy { okhttpCache }, AppPlatform.Phone)
        val sessionRefresher = AurisSessionRefresher(syncAccountManager, syncServiceManager)

        val syncManager = SyncManagerImpl(
            eventHorizon = EventHorizon(TestEventSink()),
            context = context,
            settings = mock(),
            syncAccountManager = syncAccountManager,
            syncServiceManager = syncServiceManager,
            sessionRefresher = sessionRefresher,
            moshi = moshi,
            notificationManager = mock(),
        )
        // make sure the test account is signed out
        runBlocking { syncManager.signOut() }

        authenticator = PocketCastsAccountAuthenticator(context, syncManager, SignInActivity::class.java)
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    /**
     * Test a successful token refresh.
     */
    @Test
    fun getAuthTokenSuccess() {
        val response = MockResponse()
            .setResponseCode(HttpURLConnection.HTTP_OK)
            .setBody(
                """
                {
                    "access_token": "new access token",
                    "refresh_token": "refresh token",
                    "expires_in": 1800,
                    "account": {"id": "79424ba0-f09b-013b-249c-566ad7a4dc9d", "email": "support@pocketcasts.com"}
                }
                """.trimIndent(),
            )
        mockWebServer.enqueue(response)

        val bundle = authenticator.getAuthToken(
            response = null,
            account = account,
            authTokenType = null,
            options = null,
        )
        assertNotNull(bundle)
        assertEquals(account.name, bundle.getString(AccountManager.KEY_ACCOUNT_NAME))
        assertEquals(account.type, bundle.getString(AccountManager.KEY_ACCOUNT_TYPE))
        assertEquals("new access token", bundle.getString(AccountManager.KEY_AUTHTOKEN))

        // check the token refresh endpoint was called
        val request = mockWebServer.takeRequest(5, TimeUnit.SECONDS)
        // The account service owns the session: refreshing goes to its route, not the Server's.
        assertEquals("/api/v1/account/refresh", request?.path)
        assertEquals(
            """{"refresh_token":"refresh_token"}""",
            request?.body?.readUtf8(),
        )
    }

    /**
     * When the user's refresh token has expired test the sign in intent is returned.
     */
    @Test
    fun getAuthTokenExpiredRefreshToken() {
        // The refusal the account service sends for a refresh token it does not know: 401
        val response = MockResponse()
            .setResponseCode(HttpURLConnection.HTTP_UNAUTHORIZED)
            .setBody(
                """
                {
                    "error": "invalid_grant",
                    "error_description": "The provided grant is invalid, expired or has been revoked.",
                    "error_uri": ""
                }
                """.trimIndent(),
            )
        mockWebServer.enqueue(response)

        val bundle = authenticator.getAuthToken(
            response = null,
            account = account,
            authTokenType = null,
            options = null,
        )
        assertNotNull(bundle)

        // if the refresh token has expired and they need to sign in again an intent is returned to the login page
        val intent = BundleCompat.getParcelable(bundle, AccountManager.KEY_INTENT, Intent::class.java)
        assertNotNull(intent)
        assertEquals(SignInActivity::class.java.name, intent?.component?.className)

        // check the token refresh endpoint was called
        val request = mockWebServer.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("/api/v1/account/refresh", request?.path)
    }

    /**
     * When the server returns an error an exception should be thrown.
     */
    @Test
    fun getAuthTokenServerError() {
        // Return a HTTP status code 500 which means there was an internal server error
        val response = MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR)
        mockWebServer.enqueue(response)

        assertThrows("A server error should cause a network exception", NetworkErrorException::class.java) {
            authenticator.getAuthToken(
                response = null,
                account = account,
                authTokenType = null,
                options = null,
            )
        }

        // check the token refresh endpoint was called
        val request = mockWebServer.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("/api/v1/account/refresh", request?.path)
    }

    /**
     * The account advertises no features, so only an empty request can be satisfied.
     */
    @Test
    fun hasFeatures() {
        val noFeatures = authenticator.hasFeatures(null, account, emptyArray())
        assertTrue(noFeatures.getBoolean(AccountManager.KEY_BOOLEAN_RESULT))

        val unknownFeature = authenticator.hasFeatures(null, account, arrayOf("unsupported_feature"))
        assertEquals(false, unknownFeature.getBoolean(AccountManager.KEY_BOOLEAN_RESULT))
    }
}
