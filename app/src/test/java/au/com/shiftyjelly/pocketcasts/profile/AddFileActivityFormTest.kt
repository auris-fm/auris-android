package au.com.shiftyjelly.pocketcasts.profile

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.profile.cloud.AddFileActivity
import com.google.firebase.FirebaseApp
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The add-file form is a normal local feature: the activity itself must present an
 * editable form (no read-only lock, no upsell banner, a tappable image) and its save
 * must get past the gate with a filled-in name.
 *
 * `AddFileFormTest` covers the form data only; this is the control that fails if
 * `AddFileActivity` re-locks the form or the save path.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [35])
class AddFileActivityFormTest {
    @get:Rule val hiltRule = HiltAndroidRule(this)

    private val mainDispatcher = UnconfinedTestDispatcher()
    private val controllers = mutableListOf<ActivityController<AddFileActivity>>()

    private fun buildActivity(): AddFileActivity {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        val controller = Robolectric.buildActivity(AddFileActivity::class.java, Intent(context, AddFileActivity::class.java))
        controllers.add(controller)
        return controller.setup().get()
    }

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        FirebaseApp.initializeApp(app)
        @Suppress("DEPRECATION")
        android.provider.Settings.Secure.putString(
            app.contentResolver,
            android.provider.Settings.System.ANDROID_ID,
            "testdev1",
        )
        Dispatchers.setMain(mainDispatcher)
        hiltRule.inject()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        controllers.forEach { it.destroy() }
    }

    @Test
    fun `the activity presents an editable form`() {
        val activity = buildActivity()

        assertFalse(activity.isReadOnly)
        assertFalse(activity.isUpgradeVisible)
        assertTrue(activity.isImageClickable)
    }

    @Test
    fun `saving a named file gets past the save gate`() {
        val activity = buildActivity()
        activity.name = "My recording"
        activity.dataUri = Uri.parse("content://test.invalid/recording.mp3")

        activity.saveFile()
        shadowOf(Looper.getMainLooper()).idle()

        // The bogus uri fails validation, so reaching the error dialog proves
        // the save gate let a filled-in form through.
        assertNotNull(ShadowDialog.getLatestDialog())
    }
}
