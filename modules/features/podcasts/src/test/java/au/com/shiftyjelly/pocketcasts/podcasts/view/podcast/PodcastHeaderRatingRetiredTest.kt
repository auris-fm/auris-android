package au.com.shiftyjelly.pocketcasts.podcasts.view.podcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastRatings
import au.com.shiftyjelly.pocketcasts.podcasts.view.components.ratings.PodcastRating
import au.com.shiftyjelly.pocketcasts.podcasts.view.podcast.PodcastFolderIcon.NotInFolder
import au.com.shiftyjelly.pocketcasts.podcasts.viewmodel.PodcastRatingsViewModel.RatingState
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The podcast header no longer offers ratings.
 *
 * Stars are stored against the Pocket Casts account and read from its API. The account service has
 * no rating store, so the row could only ever load nothing -- and tapping it opened a "rate this
 * podcast" screen that signs in to Pocket Casts.
 *
 * The row announced itself with a content description ("Podcast Star Rating"), which is what makes
 * its absence checkable: [PodcastRating] still draws that description when used directly, so a
 * header without it is a header that never drew the row.
 */
@RunWith(RobolectricTestRunner::class)
class PodcastHeaderRatingRetiredTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val ratingContentDescription = "Podcast Star Rating"

    private val loadedRating = RatingState.Loaded(
        PodcastRatings(
            podcastUuid = "podcast-uuid",
            average = 4.5,
            total = 12,
        ),
    )

    @Composable
    private fun Header(rating: RatingState = loadedRating) {
        AppTheme(Theme.ThemeType.LIGHT) {
            PodcastHeader(
                uuid = "podcast-uuid",
                title = "A podcast",
                category = "Technology",
                author = "An author",
                networkListId = null,
                explicit = false,
                description = AnnotatedString("A description"),
                podcastInfoState = PodcastInfoState(
                    author = "An author",
                    networkListId = null,
                    link = null,
                    schedule = null,
                    next = null,
                ),
                linkColor = Color.Unspecified,
                rating = rating,
                isFollowed = false,
                areNotificationsEnabled = false,
                isFundingUrlAvailable = false,
                folderIcon = NotInFolder,
                isHeaderExpanded = true,
                isDescriptionExpanded = false,
                contentPadding = PaddingValues(0.dp),
                useBlurredArtwork = false,
                onClickCategory = {},
                onClickNetwork = {},
                onClickFollow = {},
                onClickUnfollow = {},
                onClickFolder = {},
                onClickNotification = {},
                onClickDonate = {},
                onClickSettings = {},
                onClickWebsiteLink = {},
                onToggleHeader = {},
                onToggleDescription = {},
                onLongClickArtwork = {},
                onArtworkAvailable = {},
            )
        }
    }

    @Test
    fun `the header draws no rating row even when ratings are loaded`() {
        composeTestRule.setContent { Header() }

        composeTestRule.onNodeWithContentDescription(ratingContentDescription).assertDoesNotExist()
    }

    @Test
    fun `the rating composable itself still announces the description`() {
        // Guards the test above: the description is what the retired row contributed, so it has to
        // exist somewhere for its absence in the header to mean anything.
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                PodcastRating(state = loadedRating, onClick = {})
            }
        }

        composeTestRule.onNodeWithContentDescription(ratingContentDescription).assertExists()
    }

    @Test
    fun `the header still draws its own content, so the absence above is the rating row alone`() {
        composeTestRule.setContent { Header() }

        // The title carries an inline chevron, so it is not a plain text node; the author is.
        composeTestRule.onNodeWithText("An author").assertExists()
    }
}
