package au.com.shiftyjelly.pocketcasts.servers.di

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The user agent the app sends to Pocket Casts' servers is a fixed string.
 *
 * It is gated by Pocket Casts' own servers, which read the version from it, so it must keep
 * reporting the version it always has rather than the app version name (Auris 1.0). It must not
 * read anything from BuildConfig.VERSION_NAME or the version properties.
 */
class InternalUserAgentTest {

    @Test
    fun `the internal user agent keeps reporting the Pocket Casts version`() {
        assertEquals("Pocket Casts/Android/8.26.3", InterceptorModule.PC_INTERNAL_USER_AGENT)
    }

    @Test
    fun `the internal user agent does not carry the app version name`() {
        assertFalse(
            "the user agent must not read the app version name",
            InterceptorModule.PC_INTERNAL_USER_AGENT.startsWith("Pocket Casts/Android/1.0"),
        )
    }
}
