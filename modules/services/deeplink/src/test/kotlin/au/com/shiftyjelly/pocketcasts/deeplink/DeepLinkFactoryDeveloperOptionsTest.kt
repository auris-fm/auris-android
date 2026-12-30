package au.com.shiftyjelly.pocketcasts.deeplink

import android.content.Intent
import android.content.Intent.ACTION_VIEW
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The developer deep link is a build tool, not a user feature: a release build must answer
 * nothing, a debug build must still answer.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class DeepLinkFactoryDeveloperOptionsTest {

    private fun intent() = Intent(ACTION_VIEW).setData(Uri.parse("pktc://developer_options"))

    @Test
    fun `a release build answers nothing for the developer deep link`() {
        val factory = DeepLinkFactory(developerOptionsEnabled = false)

        assertNull(factory.create(intent()))
    }

    @Test
    fun `a debug build opens the developer screen`() {
        val factory = DeepLinkFactory(developerOptionsEnabled = true)

        assertEquals(DeveloperOptionsDeeplink, factory.create(intent()))
    }
}
