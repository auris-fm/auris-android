package au.com.shiftyjelly.pocketcasts.profile.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Adding a local file is a local player feature with no Pocket Casts call:
 * the form is editable, never locked and never shows the Plus banner.
 */
class AddFileFormTest {
    private val form = AddFileForm.Editable

    @Test
    fun `the form is editable`() {
        assertFalse(form.isReadOnly)
    }

    @Test
    fun `the upgrade banner never shows`() {
        assertFalse(form.isUpgradeVisible)
    }

    @Test
    fun `the image is clickable`() {
        assertTrue(form.isImageClickable)
    }
}
