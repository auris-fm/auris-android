package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import android.accounts.AccountManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManagerImpl
import au.com.shiftyjelly.pocketcasts.repositories.sync.TokenErrorNotification
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.InMemoryChoicePersistence
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SharingChoiceState
import com.automattic.eventhorizon.EventHorizon
import dagger.Lazy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit

/**
 * Controls for the bot review of `5f2dd8e55b` (fold commit):
 *
 * 1. ONE account read per answer (blocking finding, `apply`): the admission check and the
 *    persist must use the SAME account snapshot, so an account switch landing between the two
 *    reads cannot persist the old account's ENROLLED answer under the new account's name.
 * 2. Session end clears the projection (blocking finding, `VoiceSharingAccountStartup`): the
 *    row and "Delete shared data" read the projection, so it must die with the session instead
 *    of rendering the previous account's enrollment for the next one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Bot5f2dd8e55bFoldControlTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun realAuth(): SyncAccountManagerImpl = SyncAccountManagerImpl(
        tokenErrorNotification = TokenErrorNotification(mock(EventHorizon::class.java), context),
        accountManager = AccountManager.get(context),
    )

    private fun addAccount(auth: SyncAccountManagerImpl, email: String) {
        auth.addAccount(email, "uuid-$email", RefreshToken("refresh-$email"), AccessToken("token-$email"), LoginIdentity.PocketCasts)
    }

    private fun enrolledJson(): String = """
        {"schema_version":1,"plan":"free","voice_sharing_enrolled":true,
         "enrollment_epoch":"epoch-1","accepted_disclosure_version":"voice-sharing-v1",
         "withdrawal_state":"active"}
    """.trimIndent()

    // ---- Control 1: single account snapshot across check and persist -------------------------

    @Test
    fun `an answer persists under the account read once, not a later different one`() {
        val server = MockWebServer().apply { start() }
        val api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")).client(OkHttpClient()).build())
        val state = VoiceSharingAccountState()
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(200).setBody(enrolledJson())
        }

        val reads = java.util.concurrent.atomic.AtomicInteger()
        // switchAfterNextRead: once flipped, the FIRST read still answers account-a and every
        // LATER read answers account-b — a switch landing between the old code's two reads.
        val switchAfterNextRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val operations = VoiceSharingAccountOperations(
            api = api,
            state = state,
            currentAccountName = {
                val n = reads.getAndIncrement()
                // issue() and the answer's own admission read answer a; anything AFTER that
                // single snapshot (the old code's second read at persist time, after issue()'s
                // own two) answers b.
                if (switchAfterNextRead.get() && n >= 3) "b@example.com" else "a@example.com"
            },
            aurisToken = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
                override suspend fun currentToken(): String? = "auris-token"
                override fun <T> withCurrentCachedToken(block: (String?) -> T): T = block("auris-token")
            },
            savedSharingChoice = store,
        )

        var result: VoiceSharingMutationResult
        runBlocking {
            // A live projection is a precondition for the PUT (the switch reads the current state).
            switchAfterNextRead.set(false)
            assertTrue("the current state must be readable", operations.refreshProjection())
            reads.set(0)
            switchAfterNextRead.set(true)
            result = operations.setVoiceSharing(enrolled = true, acceptedDisclosureVersion = "voice-sharing-v1")
        }

        assertEquals("the mutation answer must apply", VoiceSharingMutationResult.Applied::class, result::class)
        assertEquals(
            "the ENROLLED record must sit under the answer's OWN account, never a later read's",
            SharingChoiceState.ENROLLED,
            store.read("a@example.com")?.state,
        )
        assertNull("no record may be written for the switched-to account", store.read("b@example.com"))
        server.shutdown()
    }

    // ---- Sign-out sends a pending off BEFORE the session drops (@spec 906fdff8) ---------------

    /**
     * [tokenOutlivesSignOut] models the window the sign-out attempt exists for: the Auris bearer is
     * still mintable while the account is leaving. Production's provider fails closed once the
     * session refresh token is gone (`a token is never served once the account's credential is
     * gone`, AurisTokenProviderTest), so the attempt is a best effort, never a guarantee.
     */
    private fun startupFor(
        server: MockWebServer,
        store: SavedSharingChoiceStore,
        tokenOutlivesSignOut: Boolean = true,
    ): VoiceSharingAccountStartup {
        val retrofit = Retrofit.Builder().baseUrl(server.url("/")).client(OkHttpClient()).build()
        val auth = realAuth()
        return VoiceSharingAccountStartup(
            syncAccountManager = auth,
            context = context,
            retrofit = Lazy { retrofit },
            aurisToken = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
                override suspend fun currentToken(): String? =
                    if (tokenOutlivesSignOut || auth.getAccount() != null) "auris-token" else null

                override fun <T> withCurrentCachedToken(block: (String?) -> T): T =
                    block(if (tokenOutlivesSignOut || auth.getAccount() != null) "auris-token" else null)
            },
            savedSharingChoice = store,
        )
    }

    private fun awaitFlagCleared(store: SavedSharingChoiceStore, account: String): Boolean {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (store.read(account)?.pendingOff != true) return true
            Thread.sleep(20)
        }
        return false
    }

    @Test
    fun `one app start with a pending off sends exactly one DELETE and clears the flag`() {
        val auth = realAuth()
        val account = "coldstart@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setResponseCode(204))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        // The flag exists BEFORE the start, as after a restart that never got its 204.
        assertTrue(store.recordPendingOff(account))
        val startup = startupFor(server, store)

        startup.initializeOnAppStart()

        assertEquals("the start sends exactly one DELETE", "DELETE", server.takeRequest(5, TimeUnit.SECONDS)?.method)
        assertTrue("the 204 cleared the flag", awaitFlagCleared(store, account))
        assertNull("no second request follows", server.takeRequest(1, TimeUnit.SECONDS))
        server.shutdown()
    }

    private fun projectionJson(): String = """
        {"schema_version":1,"plan":"free","voice_sharing_enrolled":false,
         "enrollment_epoch":null,"accepted_disclosure_version":null,
         "withdrawal_state":"not_enrolled"}
    """.trimIndent()

    @Test
    fun `two sign-out observers produce exactly one DELETE`() {
        val auth = realAuth()
        val account = "observed@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        // The startup's ordinary GET (no saved choice yet) answers first.
        server.enqueue(MockResponse().setResponseCode(200).setBody(projectionJson()))
        server.enqueue(MockResponse().setResponseCode(204))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        // Wait for the startup GET so the init resend's flag check has already run empty; the off
        // becomes pending only now, as from a mid-session tap that never got its 204.
        server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(store.recordPendingOff(account))

        auth.signOut()
        startup.reconcileAndNotifySessionEnd()
        startup.reconcileAndNotifySessionEnd() // a second observer of the same sign-out

        // the startup's ordinary GET was already drained above; the next request is the off's
        val deleted = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("exactly one DELETE", "DELETE", deleted?.method)
        assertTrue("the 204 cleared the flag", awaitFlagCleared(store, account))
        assertNull("no second request follows", server.takeRequest(1, TimeUnit.SECONDS))
        server.shutdown()
    }

    @Test
    fun `the sign-out observer returns at once while the send is still in flight`() {
        val auth = realAuth()
        val account = "slow@example.com"
        addAccount(auth, account)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                Thread.sleep(3_000) // a slow network: the send takes 3s
                return MockResponse().setResponseCode(204)
            }
        }
        server.start()
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(store.recordPendingOff(account))

        auth.signOut()
        val began = System.nanoTime()
        startup.reconcileAndNotifySessionEnd()
        val returnedWithinMs = (System.nanoTime() - began) / 1_000_000
        assertTrue(
            "the sign-out path must not block its caller while the send runs (took ${returnedWithinMs}ms)",
            returnedWithinMs < 2_000,
        )
        assertTrue("the send still lands", awaitFlagCleared(store, account))
        server.shutdown()
    }

    @Test
    fun `a pending off is attempted under the signing-out account and a 204 clears the flag`() {
        val auth = realAuth()
        val account = "leaving@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        // The startup's ordinary GET answers first (no saved choice at start); the 204 is the off's.
        server.enqueue(MockResponse().setResponseCode(200).setBody(projectionJson()))
        server.enqueue(MockResponse().setResponseCode(204))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        server.takeRequest(5, TimeUnit.SECONDS)!! // the startup GET: the init resend has already run empty
        assertTrue("PREMISE: an off is pending for the signing-out account", store.recordPendingOff(account))

        auth.signOut()
        startup.reconcileAndNotifySessionEnd()

        val deleted = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("the DELETE left the device during sign-out, under that account", "DELETE", deleted?.method)
        assertTrue(deleted!!.path!!.startsWith("/api/v1/account/voice-sharing/data"))
        assertTrue(
            "the confirmed 204 cleared the flag while the credential was still held",
            awaitFlagCleared(store, account),
        )
        assertEquals(SharingChoiceState.WITHDRAWN, store.read(account)?.state)
        server.shutdown()
    }

    @Test
    fun `a pending off the server does not confirm during sign-out stays pending for the next sign-in`() {
        val auth = realAuth()
        val account = "staying@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        // ONE response for the startup GET (it fails, so nothing is saved); every later request —
        // the sign-out attempt — answers 500 as well, which is what this test turns on.
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        server.takeRequest(5, TimeUnit.SECONDS)!!
        // Let the failed startup refresh settle before the flag exists, so the only attempt after
        // this point is the sign-out's.
        Thread.sleep(200)
        server.takeRequest(500, TimeUnit.MILLISECONDS) // a retry, if one was queued
        store.recordPendingOff(account)

        auth.signOut()
        startup.reconcileAndNotifySessionEnd()

        var deleted: RecordedRequest? = null
        repeat(3) {
            val r = server.takeRequest(2, TimeUnit.SECONDS) ?: return@repeat
            if (r.method == "DELETE") deleted = r
        }
        assertEquals("one attempt was made", "DELETE", deleted?.method)
        assertTrue(
            "an unconfirmed off stays pending for the account's next sign-in",
            store.read(account)?.pendingOff == true,
        )
        server.shutdown()
    }

    // ---- Control 2: session end clears the projection -----------------------------------------

    @Test
    fun `an account switch clears the previous session's projection`() {
        val auth = realAuth()
        addAccount(auth, "a@example.com")
        val server = MockWebServer().apply { start() }
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val retrofit = Retrofit.Builder().baseUrl(server.url("/")).client(OkHttpClient()).build()
        val startup = VoiceSharingAccountStartup(
            syncAccountManager = auth,
            context = context,
            retrofit = Lazy { retrofit },
            aurisToken = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
                override suspend fun currentToken(): String? = "auris-token"
                override fun <T> withCurrentCachedToken(block: (String?) -> T): T = block("auris-token")
            },
            savedSharingChoice = store,
        )
        startup.initializeOnAppStart()

        // The old session had a live projection (as after any applied answer).
        startup.state.publish(VoiceSharingAccountProjectionTestFixtures.enrolled()!!)

        // A real session end: the signed-in email disappears (logout).
        auth.signOut()
        startup.reconcileAndNotifySessionEnd()

        assertNull(
            "the projection must be cleared on session end so the next account never renders the previous one",
            startup.state.projection.value,
        )
        server.shutdown()
    }
}

object VoiceSharingAccountProjectionTestFixtures {
    fun enrolled(): VoiceSharingAccountProjection? = ProjectionJsonParser.parse(
        """
        {"schema_version":1,"plan":"free","voice_sharing_enrolled":true,
         "enrollment_epoch":"epoch-1","accepted_disclosure_version":"voice-sharing-v1",
         "withdrawal_state":"active"}
        """.trimIndent(),
    )
}
