package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoice
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SharingChoicePersistence
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SharingChoiceState
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Retrofit

/**
 * What survives a `401`, and what does not.
 *
 * Two outcomes, and they are not the same event even though the server sends the same status. If
 * the session can renew, the user still holds a working credential -- they were simply on a token
 * that had expired -- so consent and local data must be exactly as they were. If it cannot renew,
 * the credential is dead and the account state it authorized has to go, or the user is left looking
 * at a sharing setting that says "on" for an account they are not signed into.
 *
 * "Nothing commits" (no projection is published) is not enough to check either one: both outcomes
 * publish nothing, so a test that stops there passes whether the data was preserved or destroyed.
 */
@RunWith(RobolectricTestRunner::class)
class UnauthSurvivesRenewalTest {

    private lateinit var server: MockWebServer
    private val account = "user@example.com"

    private class MemoryStore : SharingChoicePersistence {
        private val entries = mutableMapOf<String, SavedSharingChoice>()
        override fun read(account: String): SavedSharingChoice? = entries[account]
        override fun write(choice: SavedSharingChoice): Boolean {
            entries[choice.account] = choice
            return true
        }
    }

    /** A token that renews on demand, or refuses to. */
    private class Session(
        @Volatile var value: String? = "token-1",
        private val renew: (() -> String?)?,
        val renewals: AtomicInteger = AtomicInteger(0),
    ) : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
        override suspend fun currentToken(): String? = value
        override suspend fun currentTokenForFence(): String? = value
        override suspend fun refreshToken() {
            renewals.incrementAndGet()
            renew?.invoke()?.let { value = it }
        }
    }

    private val cleared = AtomicInteger(0)
    private val store = SavedSharingChoiceStore(MemoryStore())

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store.recordEnrolled(account, epoch = "epoch-1", acceptedDisclosureVersion = "v1")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun operations(session: Session) = VoiceSharingAccountOperations(
        api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
        state = VoiceSharingAccountState(),
        currentAccountName = { account },
        aurisToken = session,
        onCredentialInvalid = {
            // The irreversible path: drop the consent record. This is what the app does when the
            // credential is known dead -- keeping it would admit captures for a dead session.
            cleared.incrementAndGet()
            store.recordNotEnrolled(account)
        },
        savedSharingChoice = store,
    )

    @Test
    fun `a 401 on a session that renews leaves consent and local data intact`() = runBlocking {
        val session = Session(renew = { "token-2" })

        server.enqueue(MockResponse().setResponseCode(401))
        operations(session).refreshProjection()

        assertEquals("the session renews", 1, session.renewals.get())
        assertEquals("and the credential is not treated as dead", "token-2", session.value)

        // The assertions this test exists for: the user's choice is still there, unchanged.
        val saved = store.read(account)
        assertNotNull("an expired token does not discard the saved choice", saved)
        assertEquals(SharingChoiceState.ENROLLED, saved!!.state)
        assertEquals("the consent epoch survives", "epoch-1", saved.epoch)
        assertEquals("and the accepted disclosure version", "v1", saved.acceptedDisclosureVersion)
        assertEquals("nothing on the irreversible path ran", 0, cleared.get())
    }

    @Test
    fun `a 401 on a session that cannot renew discards consent and local data`() = runBlocking {
        val session = Session(renew = null) // the renewal is refused

        server.enqueue(MockResponse().setResponseCode(401))
        operations(session).refreshProjection()

        assertEquals("the session still tried to renew", 1, session.renewals.get())
        assertEquals("the irreversible path runs once", 1, cleared.get())

        val saved = store.read(account)
        assertNotNull("a record is written so the absence of consent is explicit", saved)
        assertEquals("the choice is no longer ENROLLED", SharingChoiceState.NOT_ENROLLED, saved!!.state)
        assertNull("and no stale consent epoch survives it", saved.epoch)
    }
}
