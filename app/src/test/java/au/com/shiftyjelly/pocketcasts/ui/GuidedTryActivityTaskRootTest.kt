package au.com.shiftyjelly.pocketcasts.ui

import android.app.Activity
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Finishing the guided try lands the user in the app (spec onboarding.md):
 * when the notification started the try with the process dead, the try is the
 * task's root and starting MainActivity before finishing reveals the app;
 * when something sits beneath it, finishing just reveals that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class GuidedTryActivityTaskRootTest {

    @Test
    fun `finishing as the task root starts the app`() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.setup()
        // Launched alone, the activity is the task's root.
        check(controller.get().isTaskRoot)
        controller.get().finishGuidedTryAsTaskRootIfNeeded()

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val started = shadowOf(app).nextStartedActivity
        assertEquals("au.com.shiftyjelly.pocketcasts.ui.MainActivity", started.component?.className)
    }

    @Test
    fun `finishing above an existing task does not start the app`() {
        // Something beneath the try (the app was running, a page is showing):
        // not the task's root.
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.setup()
        controller.get().finishGuidedTryAsTaskRootIfNeeded(isTaskRoot = false)

        assertNull(shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity)
    }
}
