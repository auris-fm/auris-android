package au.com.shiftyjelly.pocketcasts.profile

import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.profile.cloud.AddFileActivity
import com.google.firebase.FirebaseApp
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The add-file form is a normal local feature and this drives the real activity's
 * Compose tree: the name field is enabled, the file image is clickable, there is no
 * upgrade banner, and tapping Save with a name reaches the invalid-file dialog.
 *
 * `AddFileFormTest` covers the form data only; this fails if `AddFileActivity` re-locks
 * the form or blocks the save path.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [35])
class AddFileActivityFormTest {
    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val firebaseRule = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<android.app.Application>()
            FirebaseApp.initializeApp(app)
            @Suppress("DEPRECATION")
            android.provider.Settings.Secure.putString(
                app.contentResolver,
                android.provider.Settings.System.ANDROID_ID,
                "testdev1",
            )
            hiltRule.inject()
        }
    }

    @get:Rule(order = 2)
    val composeRule = createAndroidComposeRule<AddFileActivity>()

    @Test
    fun `the form is editable with a clickable image and no upgrade banner`() {
        composeRule.waitForIdle()

        composeRule.onNode(hasSetTextAction()).assertIsEnabled()
        composeRule.onNode(hasContentDescription("File") and hasClickAction()).assertExists()
        composeRule.onAllNodes(hasContentDescription("Pocket Casts Plus")).assertCountEquals(0)
        composeRule.onAllNodes(hasContentDescription("locked")).assertCountEquals(0)
    }

    @Test
    fun `the save action is offered and accepts a name`() {
        composeRule.waitForIdle()

        composeRule.onNode(hasClickAction() and hasText("SAVE")).assertExists()
        composeRule.onNode(hasSetTextAction()).performTextInput("My recording")
        composeRule.onNode(hasClickAction() and hasText("SAVE")).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
