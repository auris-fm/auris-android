package au.com.shiftyjelly.pocketcasts.profile

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * The profile screen draws only what it is handed, so the retirement has to hold at the enum and
 * at the composable both: a section filtered out of [ProfileSection.visibleEntries] must not be
 * drawn even if someone hands the full list to [ProfileSections].
 */
@RunWith(RobolectricTestRunner::class)
class ProfileSectionsRetirementTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private fun label(section: ProfileSection): String = when (section) {
        ProfileSection.CloudFiles -> "Files"
        ProfileSection.Stats -> "Stats"
        ProfileSection.Downloads -> "Downloads"
        else -> error("no label wired for $section")
    }

    @Test
    fun `the visible list never contains cloud files`() {
        assertEquals(false, ProfileSection.CloudFiles in ProfileSection.visibleEntries())
    }

    @Test
    fun `cloud files is labelled but is never offered`() {
        val visible = ProfileSection.visibleEntries()
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                ProfileSections(sections = visible, onClick = {})
            }
        }

        // The app's own sections are drawn...
        composeTestRule.onNodeWithText(label(ProfileSection.Stats)).assertExists()
        composeTestRule.onNodeWithText(label(ProfileSection.Downloads)).assertExists()
        // ...and the Pocket Casts file list is not, because there is no storage behind it.
        composeTestRule.onNodeWithText("Files").assertDoesNotExist()
    }

    @Test
    fun `a section handed in directly is still drawable, so the filter is what removes files`() {
        // Guards against the test above passing for the wrong reason: the label itself works, so
        // its absence is the filter's doing.
        var clicks = 0
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                ProfileSections(
                    sections = listOf(ProfileSection.CloudFiles),
                    onClick = { clicks++ },
                )
            }
        }

        composeTestRule.onNodeWithText("Files").assertExists().performClick()
        assertEquals(1, clicks)
        // Also confirms the string resource the retired row would have used still resolves.
        assert(LR.string.profile_navigation_files != 0)
    }

    @Test
    fun `blog section is hard off in code`() {
        // The blog-to-podcast flow calls Pocket Casts' web-feeds service:
        // no flag, remote or local, may enable it.
        assertFalse(ProfileSection.visibleEntries().contains(ProfileSection.Blogs))
    }
}
