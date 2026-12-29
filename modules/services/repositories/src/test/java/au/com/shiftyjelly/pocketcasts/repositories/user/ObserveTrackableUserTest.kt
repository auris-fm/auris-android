package au.com.shiftyjelly.pocketcasts.repositories.user

import au.com.shiftyjelly.pocketcasts.crashlogging.User
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import com.jakewharton.rxrelay2.BehaviorRelay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(MockitoJUnitRunner::class)
class ObserveTrackableUserTest {

    private lateinit var sut: ObserveTrackableUser

    @Mock
    private lateinit var syncManager: SyncManager

    @Before
    fun setUp() {
        sut = ObserveTrackableUser(syncManager)
    }

    @Test
    fun `given a signed-in user, when requesting user details then provide the account id only`() = runTest {
        val loggedIn: BehaviorRelay<Boolean> = BehaviorRelay.createDefault(true)
        whenever(syncManager.isLoggedInObservable).thenReturn(loggedIn)
        whenever(syncManager.getUuid()).thenReturn("5a1c2e7d-account")

        val result = sut.invoke().first()

        assertEquals(User("5a1c2e7d-account"), result)
        verify(syncManager, never()).getEmail()
    }

    @Test
    fun `given a signed-out user, when requesting user details then return null`() = runTest {
        val loggedOut: BehaviorRelay<Boolean> = BehaviorRelay.createDefault(false)
        whenever(syncManager.isLoggedInObservable).thenReturn(loggedOut)

        val result = sut.invoke().first()

        assertNull(result)
        verify(syncManager, never()).getEmail()
    }

    @Test
    fun `given a signed-in user without an account id, when requesting user details then return null`() = runTest {
        val loggedIn: BehaviorRelay<Boolean> = BehaviorRelay.createDefault(true)
        whenever(syncManager.isLoggedInObservable).thenReturn(loggedIn)
        whenever(syncManager.getUuid()).thenReturn(null)

        val result = sut.invoke().first()

        assertNull(result)
    }
}
