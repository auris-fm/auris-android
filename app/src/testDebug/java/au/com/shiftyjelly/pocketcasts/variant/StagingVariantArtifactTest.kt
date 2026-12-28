package au.com.shiftyjelly.pocketcasts.variant

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.BuildConfig
import au.com.shiftyjelly.pocketcasts.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The staging build's packaged identity, from build-variants.md: the check reads the
 * values the ARTIFACT carries — merged resources and BuildConfig of the variant under
 * test — never the build script. Under `testDebugUnitTest` this reads the `debug`
 * variant, which is the staging build (arch/android.md, Build variants).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StagingVariantArtifactTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `the staging build's name is Auris Staging`() {
        assertEquals("Auris Staging", context.getString(R.string.app_name))
    }

    @Test
    fun `the staging app id is fm auris debug`() {
        assertEquals("fm.auris.debug", BuildConfig.APPLICATION_ID)
    }

    @Test
    fun `the staging icon tile is Amber 500`() {
        // Amber 500, visual-identity.md.
        assertEquals(0xFFE0974B.toInt(), context.getColor(R.color.staging_icon_background))
    }

    @Test
    fun `the packaged launcher icon is the adaptive staging icon`() {
        // Resolves what the artifact actually installs — an AdaptiveIconDrawable whose
        // background is the Amber tile. A plain-mipmap overlay would lose to the images
        // module's -v26 icon on API 26+, and this resolution is what catches that.
        val drawable = context.getDrawable(R.mipmap.ic_launcher)
        assertTrue(
            "launcher icon is ${(drawable?.javaClass?.simpleName)}, not an adaptive icon",
            drawable is android.graphics.drawable.AdaptiveIconDrawable,
        )
        val background = (drawable as android.graphics.drawable.AdaptiveIconDrawable).background
        val pixel = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888).also {
            background.setBounds(0, 0, 1, 1)
            background.draw(android.graphics.Canvas(it))
        }.getPixel(0, 0)
        assertEquals(0xFFE0974B.toInt(), pixel and 0xFFFFFFFF.toInt())
    }

    @Test
    fun `the staging build points at the staging Auris cloud`() {
        assertEquals("https://api-staging.auris.fm", BuildConfig.AURIS_GATEWAY_URL)
    }

    @Test
    fun `the staging build points at Pocket Casts' test servers`() {
        assertEquals("https://api.pocketcasts.net", BuildConfig.SERVER_API_URL)
        assertTrue(BuildConfig.SERVER_MAIN_URL.endsWith(".net"))
    }

    @Test
    fun `the staging batch carries the source commit`() {
        assertTrue(BuildConfig.AURIS_COMMIT.isNotBlank())
    }
}
