package au.com.shiftyjelly.pocketcasts.account.watchsync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.repositories.sync.LoginResult
import au.com.shiftyjelly.pocketcasts.repositories.sync.SignInSource
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.servers.model.AuthResultModel
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import com.google.android.horologist.auth.data.phone.tokenshare.TokenBundleRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(MockitoJUnitRunner::class)
class WatchSyncTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    @Mock
    private lateinit var syncManager: SyncManager

    @Mock
    private lateinit var tokenBundleRepository: TokenBundleRepository<WatchSyncAuthData?>

    private lateinit var watchSync: WatchSync

    private val testRefreshToken = RefreshToken("test-refresh-token")
    private val testLoginIdentity = LoginIdentity.PocketCasts
    private val testAccessToken = AccessToken("test-access-token")

    @Before
    fun setup() {
        watchSync = WatchSync(syncManager, tokenBundleRepository)
    }

    @Test
    fun `processAuthDataChange reports failure when not logged in - token sign-in is retired`() = runTest {
        val authData = WatchSyncAuthData(testRefreshToken, testLoginIdentity)
        var callbackResult: LoginResult? = null

        whenever(syncManager.isLoggedIn()).thenReturn(false)

        watchSync.processAuthDataChange(
            data = authData,
            onResult = { result -> callbackResult = result },
        )

        assertTrue(callbackResult is LoginResult.Failed)
    }

    @Test
    fun `processAuthDataChange does not sign in when already logged in`() = runTest {
        // Given
        val authData = WatchSyncAuthData(testRefreshToken, testLoginIdentity)
        var onResultInvoked = false
        var onAlreadyLoggedInInvoked = false

        whenever(syncManager.isLoggedIn()).thenReturn(true)

        // When
        watchSync.processAuthDataChange(
            data = authData,
            onResult = { onResultInvoked = true },
            onAlreadyLoggedIn = { onAlreadyLoggedInInvoked = true },
        )

        // Then
        assertTrue("onResult should not be invoked when already logged in", !onResultInvoked)
        assertTrue("onAlreadyLoggedIn should be invoked when already logged in", onAlreadyLoggedInInvoked)
    }

    @Test
    fun `processAuthDataChange does nothing when auth data is null`() = runTest {
        // Given
        var callbackInvoked = false

        // When
        watchSync.processAuthDataChange(
            data = null,
            onResult = { callbackInvoked = true },
        )

        // Then
        verify(syncManager, never()).isLoggedIn()
        assertTrue("Callback should not be invoked for null data", !callbackInvoked)
    }

    @Test
    fun `sendAuthToDataLayer returns success when token saved successfully`() = runTest {
        // Given
        val authData = WatchSyncAuthData(testRefreshToken, testLoginIdentity)
        whenever(syncManager.getRefreshToken()).thenReturn(testRefreshToken)
        whenever(syncManager.getLoginIdentity()).thenReturn(testLoginIdentity)

        // When
        val result = watchSync.sendAuthToDataLayer()

        // Then
        assertTrue(result.isSuccess)
        verify(tokenBundleRepository).update(authData)
    }

    @Test
    fun `sendAuthToDataLayer clears data when no refresh token`() = runTest {
        // Given
        whenever(syncManager.getRefreshToken()).thenReturn(null)

        // When
        val result = watchSync.sendAuthToDataLayer()

        // Then
        assertTrue(result.isSuccess)
        verify(tokenBundleRepository).update(null)
    }

    @Test
    fun `sendAuthToDataLayer returns failure when update throws exception`() = runTest {
        // Given
        whenever(syncManager.getRefreshToken()).thenReturn(testRefreshToken)
        whenever(syncManager.getLoginIdentity()).thenReturn(testLoginIdentity)
        whenever(tokenBundleRepository.update(any())).thenThrow(RuntimeException("Data layer error"))

        // When
        val result = watchSync.sendAuthToDataLayer()

        // Then
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Data layer error") == true)
    }
}
