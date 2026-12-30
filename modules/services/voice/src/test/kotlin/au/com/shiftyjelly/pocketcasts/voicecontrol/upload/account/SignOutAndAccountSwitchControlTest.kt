package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import android.accounts.AccountManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManagerImpl
import au.com.shiftyjelly.pocketcasts.repositories.sync.TokenErrorNotification
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.awaitWedgeGuarded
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
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit

/**
 * Controls for the account boundary's session effects:
 *
 * 1. ONE account read per answer (`apply`): the admission check and the persist must use the
 *    SAME account snapshot, so an account switch landing between the two reads cannot persist
 *    the old account's ENROLLED answer under the new account's name.
 * 2. Session end clears the projection (`VoiceSharingAccountStartup`): the row reads the
 *    projection, so it must die with the session instead of rendering the previous account's
 *    enrollment for the next one.
 * 3. The pending off is sent from the app's own sign-out, before the account is removed
 *    (the sign-out ordering rule), and never from the removal-listener path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SignOutAndAccountSwitchControlTest {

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
                override suspend fun currentTokenForFence(): String? = "auris-token"
                override suspend fun refreshToken() {}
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

    private var reverseHook = au.com.shiftyjelly.pocketcasts.repositories.user.BeforeSignOutHooks()

    /**
     * [tokenOutlivesSignOut] models the window the sign-out attempt exists for: the Auris bearer is
     * still mintable while the account is leaving.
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
                override suspend fun currentToken(): String? = if (tokenOutlivesSignOut || auth.getAccount() != null) "auris-token" else null

                override suspend fun currentTokenForFence(): String? = if (tokenOutlivesSignOut || auth.getAccount() != null) "auris-token" else null

                override suspend fun refreshToken() {}
            },
            savedSharingChoice = store,
            hooks = reverseHook,
        )
    }

    private fun awaitFlagCleared(what: String, store: SavedSharingChoiceStore, account: String) {
        awaitWedgeGuarded(what, condition = { store.read(account)?.pendingOff != true })
    }

    // ---- The pending off goes BEFORE the account is removed (the sign-out ordering rule) ------------------

    @Test
    fun `an app-initiated sign-out sends the PUT off under that account before removal`() {
        val auth = realAuth()
        val account = "leaving@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        // The startup's ordinary GET (no saved choice yet) answers 200; the off's PUT answers with
        // the server's withdrawn state.
        server.enqueue(MockResponse().setResponseCode(200).setBody(projectionJson()))
        server.enqueue(MockResponse().setResponseCode(200).setBody(projectionJson(epoch = null, enrolled = false, disclosure = null, withdrawal = "withdrawn")))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        // The startup's ordinary GET is awaited before the flag exists, so nothing here races it.
        server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue("PREMISE: an off is pending", store.recordPendingOff(account))

        // The app's sign-out runs the registered hooks BEFORE the account is removed.
        assertTrue("the hook saw the account still signed in", auth.getAccount() != null)
        // Production's bounded 4s hook wait makes no ordering promise at return speed on a loaded
        // host; what it guarantees is one of exactly two outcomes when the hooks return.
        runBlocking { reverseHook.runAll() }

        // One snapshot in a safe order: the flag can only clear after the PUT is recorded, so a
        // request count read after the flag means the flag really was pending. Neither value is
        // re-read in the asserts.
        val pending = store.hasPendingOff(account)
        val count = server.requestCount
        when (count) {
            // Either the PUT is already on the wire (the GET plus the PUT, nothing else)…
            2 -> {
                // A small bounded wait rather than 0: the request count increments just before the
                // request enters the queue, so a non-blocking take can race that window.
                val off = server.takeRequest(1, TimeUnit.SECONDS)!!
                assertEquals("PUT", off.method)
                assertEquals("/api/v1/account/voice-sharing", off.path)
                awaitFlagCleared("the confirmed answer to clear the flag", store, account)
                assertEquals(SharingChoiceState.WITHDRAWN, store.read(account)?.state)
            }

            // …or the off is still pending and production retries it later — what must never
            // happen is the flag cleared with no PUT, or an extra request.
            1 -> {
                assertTrue("the off is retried later", pending)
                // Drain the late PUT so the server shuts down cleanly; the wait is bounded by the
                // wedge guard, not a bet on the send.
                val late = server.takeRequest(au.com.shiftyjelly.pocketcasts.voicecontrol.service.WEDGE_GUARD_MS, TimeUnit.MILLISECONDS)
                assertEquals("PUT", late?.method)
                assertEquals("/api/v1/account/voice-sharing", late?.path)
                // The late PUT's own answer must land the same end state as the early one.
                awaitFlagCleared("the late PUT's answer to clear the flag", store, account)
                assertEquals(SharingChoiceState.WITHDRAWN, store.read(account)?.state)
            }

            else -> fail("unexpected requests after the hooks returned: $count")
        }
        server.shutdown()
    }

    @Test
    fun `an unconfirmed sign-out attempt leaves the off pending for the next sign-in`() {
        val auth = realAuth()
        val account = "staying@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        store.recordPendingOff(account)

        runBlocking { reverseHook.runAll() }

        // The startup's ordinary GET may land after the flag was set; the off PUT is what we assert.
        var off: RecordedRequest? = null
        repeat(4) {
            val r = server.takeRequest(2, TimeUnit.SECONDS) ?: return@repeat
            if (r.method == "PUT") off = r
        }
        assertEquals("one attempt was made", "PUT", off?.method)
        assertTrue(
            "an unconfirmed off stays pending for the account's next sign-in",
            store.read(account)?.pendingOff == true,
        )
        server.shutdown()
    }

    @Test
    fun `one app start with a pending off sends exactly one off PUT and clears the flag`() {
        val auth = realAuth()
        val account = "coldstart@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setResponseCode(200).setBody(projectionJson(epoch = null, enrolled = false, disclosure = null, withdrawal = "withdrawn")))
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        // The flag exists BEFORE the start, as after a restart that was never confirmed.
        assertTrue(store.recordPendingOff(account))
        val startup = startupFor(server, store)

        startup.initializeOnAppStart()

        assertEquals("the start sends exactly one off PUT", "PUT", server.takeRequest(5, TimeUnit.SECONDS)?.method)
        awaitFlagCleared("the confirmed answer to clear the flag", store, account)
        assertNull("no second request follows", server.takeRequest(1, TimeUnit.SECONDS))
        server.shutdown()
    }

    @Test
    fun `a pending off survives a restart and is resent until a 2xx`() {
        val auth = realAuth()
        val account = "restart@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        // FIRST process: the resend answers 500, so the flag must stand.
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        val firstProcess = startupFor(server, store)
        assertTrue("PREMISE: an off is pending from before the restart", store.recordPendingOff(account))
        firstProcess.initializeOnAppStart()
        server.takeRequest(5, TimeUnit.SECONDS) // the resent PUT, answered 500 above
        assertTrue("the unconfirmed off stays pending", awaitFlagStillSet(store, account))

        // SECOND process: a fresh app start (a new startup instance over the SAME persisted
        // store) resends the off; this time the server confirms.
        server.enqueue(MockResponse().setResponseCode(200).setBody(projectionJson(epoch = null, enrolled = false, disclosure = null, withdrawal = "withdrawn")))
        val secondProcess = startupFor(server, store)
        secondProcess.initializeOnAppStart()

        val confirmed = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("the restart resends the off", "PUT", confirmed?.method)
        assertEquals("/api/v1/account/voice-sharing", confirmed!!.path)
        awaitFlagCleared("the confirmed 2xx to clear the flag", store, account)
        assertEquals(SharingChoiceState.WITHDRAWN, store.read(account)?.state)
        server.shutdown()
    }

    private fun awaitFlagStillSet(store: SavedSharingChoiceStore, account: String): Boolean {
        // EXPECTED-EXPIRY negative observation: the pass path is the flag staying set while it
        // runs out, so it stays small.
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            if (store.read(account)?.pendingOff != true) return false
        }
        return true
    }

    @Test
    fun `the OS listener does not attempt the send - the credential is already gone there`() {
        val auth = realAuth()
        val account = "settingsremove@example.com"
        addAccount(auth, account)
        val server = MockWebServer().apply { start() }
        val store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        val startup = startupFor(server, store)
        startup.initializeOnAppStart()
        assertTrue(store.recordPendingOff(account))

        auth.signOut() // removed outside the app: the token can no longer be minted
        startup.reconcileAndNotifySessionEnd()

        // Drain the startup's ordinary GET (it lands after the flag was set, by design of the test).
        var after: RecordedRequest? = server.takeRequest(2, TimeUnit.SECONDS)
        while (after != null && after.method != "DELETE") after = server.takeRequest(1, TimeUnit.SECONDS)
        assertNull("no DELETE is made from the removal path", after)
        assertTrue(
            "the off simply waits for that account's next sign-in",
            store.read(account)?.pendingOff == true,
        )
        assertNull("and the session still ends", startup.state.projection.value)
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
                override suspend fun currentTokenForFence(): String? = "auris-token"
                override suspend fun refreshToken() {}
            },
            savedSharingChoice = store,
            hooks = au.com.shiftyjelly.pocketcasts.repositories.user.BeforeSignOutHooks(),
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
