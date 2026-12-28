package au.com.shiftyjelly.pocketcasts.servers.refresh

import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/**
 * The device fields the app sends to Pocket Casts' servers carry the version pair those
 * servers have always seen, not the app version (Auris 1.0) — the same pin as the user
 * agent, since Pocket Casts' servers gate and log by the version in these fields too.
 */
class PinnedDeviceFieldsTest {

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

    /** Settings stub: reports the app version the servers have never seen (Auris 1.0). */
    private fun appVersionSettings(): au.com.shiftyjelly.pocketcasts.preferences.Settings {
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(au.com.shiftyjelly.pocketcasts.preferences.Settings::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getVersion" -> "1.0"

                "getVersionCode" -> 100

                else -> {
                    check(method.returnType == Void.TYPE) { "unexpected Settings call: ${method.name}" }
                    null
                }
            }
        } as au.com.shiftyjelly.pocketcasts.preferences.Settings
    }

    @Test
    fun `the import opml device fields carry the pinned Pocket Casts version pair`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        val service = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient())
            .addConverterFactory(MoshiConverterFactory.create())
            .build()
            .create(RefreshService::class.java)
        val manager = RefreshServiceManagerImpl(service, appVersionSettings())

        manager.importOpml(listOf("https://example.com/feed.xml"))

        val body = server.takeRequest().body.readUtf8()
        val av = Regex("\"av\":\"([^\"]*)\"").find(body)!!.groupValues[1]
        val ac = Regex("\"ac\":\"([^\"]*)\"").find(body)!!.groupValues[1]
        assertEquals("the device fields carry the pinned version name", "8.26.3", av)
        assertEquals("the device fields carry the pinned version code", "9475", ac)
        assertNotEquals("the device fields must not carry the app version", "1.0", av)
    }
}
