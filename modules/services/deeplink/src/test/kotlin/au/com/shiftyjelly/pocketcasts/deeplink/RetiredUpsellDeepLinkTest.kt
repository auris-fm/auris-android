package au.com.shiftyjelly.pocketcasts.deeplink

import android.content.Intent
import android.content.Intent.ACTION_VIEW
import android.net.Uri
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The upsell and cloud files deep links are retired: the entitlement grants
 * every Plus feature and files are local only, so both must answer nothing on
 * every build.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class RetiredUpsellDeepLinkTest {

    @Test
    fun `pktc upsell answers nothing`() {
        val factory = DeepLinkFactory()

        assertNull(factory.create(Intent(ACTION_VIEW).setData(Uri.parse("pktc://upsell"))))
    }

    @Test
    fun `pktc cloudfiles answers nothing`() {
        val factory = DeepLinkFactory()

        assertNull(factory.create(Intent(ACTION_VIEW).setData(Uri.parse("pktc://cloudfiles"))))
    }
}
