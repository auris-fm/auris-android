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
        assertEquals(0xFFFFC107.toInt() /* Amber 500 */, context.getColor(R.color.staging_icon_background))
    }

    @Test
    fun `the staging adaptive icon renders the mark on the amber tile`() {
        val iconXml = java.io.File("../app/src/debug/res/mipmap-anydpi/ic_launcher.xml").readText()
        assertTrue(iconXml.contains("@color/staging_icon_background"))
        assertTrue(iconXml.contains("@drawable/ic_launcher_foreground"))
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
