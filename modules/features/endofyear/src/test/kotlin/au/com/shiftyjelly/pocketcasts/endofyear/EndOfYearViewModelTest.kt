package au.com.shiftyjelly.pocketcasts.endofyear

import app.cash.turbine.Turbine
import app.cash.turbine.test
import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.models.to.RatingStats
import au.com.shiftyjelly.pocketcasts.models.to.Story
import au.com.shiftyjelly.pocketcasts.models.to.Story.CompletionRate
import au.com.shiftyjelly.pocketcasts.models.to.Story.Cover
import au.com.shiftyjelly.pocketcasts.models.to.Story.Ending
import au.com.shiftyjelly.pocketcasts.models.to.Story.LongestEpisode
import au.com.shiftyjelly.pocketcasts.models.to.Story.NumberOfShows
import au.com.shiftyjelly.pocketcasts.models.to.Story.PlusInterstitial
import au.com.shiftyjelly.pocketcasts.models.to.Story.Ratings
import au.com.shiftyjelly.pocketcasts.models.to.Story.TopShow
import au.com.shiftyjelly.pocketcasts.models.to.Story.TopShows
import au.com.shiftyjelly.pocketcasts.models.to.Story.TotalTime
import au.com.shiftyjelly.pocketcasts.models.to.Story.YearVsYear
import au.com.shiftyjelly.pocketcasts.models.to.TopPodcast
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.models.type.SubscriptionPlatform
import au.com.shiftyjelly.pocketcasts.payment.BillingCycle
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.repositories.endofyear.EndOfYearManager
import au.com.shiftyjelly.pocketcasts.repositories.endofyear.EndOfYearStats
import au.com.shiftyjelly.pocketcasts.servers.list.ListServiceManager
import au.com.shiftyjelly.pocketcasts.servers.list.PodcastList
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import au.com.shiftyjelly.pocketcasts.sharing.SharingRequest
import au.com.shiftyjelly.pocketcasts.sharing.SharingResponse
import au.com.shiftyjelly.pocketcasts.utils.accessibility.AccessibilityManager
import com.automattic.eventhorizon.EventHorizon
import java.time.Instant
import java.time.Year
import java.util.Date
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import au.com.shiftyjelly.pocketcasts.models.to.LongestEpisode as LongestEpisodeData

@OptIn(ExperimentalCoroutinesApi::class)
class EndOfYearViewModelTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private lateinit var viewModel: EndOfYearViewModel

    private val endOfYearManager = FakeEofYearManager()
    private val listServiceManager = FakeListServiceManager()
    private val plusSubscription = Subscription(
        tier = SubscriptionTier.Plus,
        billingCycle = BillingCycle.Monthly,
        platform = SubscriptionPlatform.Android,
        expiryDate = Instant.now(),
        isAutoRenewing = true,
        giftDays = 0,
    )
    private val subscriptionFlow = MutableStateFlow<Subscription?>(plusSubscription)

    private val stats = EndOfYearStats(
        playedEpisodeCount = 100,
        completedEpisodeCount = 50,
        playedPodcastIds = List(13) { "id-$it" },
        playbackTime = 200.minutes,
        lastYearPlaybackTime = 20.minutes,
        topPodcasts = List(5) {
            TopPodcast(
                uuid = "top-id-$it",
                title = "top-title-$it",
                author = "author-$it",
                playbackTimeSeconds = 100.0 * it,
                playedEpisodeCount = it,
            )
        },
        longestEpisode = LongestEpisodeData(
            episodeId = "longest-id",
            episodeTitle = "longest-title",
            podcastId = "longest-podcas-id",
            podcastTitle = "longest-podcast-title",
            durationSeconds = 420.0,
            coverUrl = "longest-cover-url",
        ),
        ratingStats = RatingStats(
            ones = 0,
            twos = 35,
            threes = 66,
            fours = 17,
            fives = 89,
        ),
    )

    @Before
    fun setUp() {
        val settings = mock<Settings>()
        val userSetting = mock<UserSetting<Subscription?>>()
        whenever(userSetting.flow).thenReturn(subscriptionFlow)
        whenever(settings.cachedSubscription).thenReturn(userSetting)

        viewModel = EndOfYearViewModel(
            year = Year.of(1000),
            topListTitle = "Top list title",
            source = StoriesActivity.StoriesSource.UNKNOWN,
            endOfYearManager = endOfYearManager,
            settings = settings,
            listServiceManager = listServiceManager,
            sharingClient = FakeSharingClient(),
            eventHorizon = EventHorizon {},
            accessibilityManager = FakeAccessibilityManager(isTalkBackEnabled = false),
        )
    }

    @Test
    fun `initialize in syncing state`() = runTest {
        viewModel.uiState.test {
            val awaitItem = awaitItem()
            assert(awaitItem is UiState.Syncing)
        }
    }

    @Test
    fun `stories never load because the feature is a hard off`() = runTest {
        viewModel.syncData()
        assertTrue(viewModel.syncFailedSignal.isCompleted)
        assertTrue(viewModel.uiState.first() is UiState.Syncing)
    }

    private class FakeEofYearManager : EndOfYearManager {
        val stats = Turbine<EndOfYearStats>()

        override suspend fun getStats(year: Year): EndOfYearStats {
            return stats.awaitItem()
        }

        override suspend fun isEligibleForEndOfYear(year: Year) = true

        override suspend fun getPlaybackStats(year: Year) = error("Not used")

        override suspend fun getPlayedEpisodeCount(year: Year) = -1
    }

    private class FakeListServiceManager : ListServiceManager {
        val podcastListUrl = CompletableDeferred<String>()

        override suspend fun createPodcastList(
            title: String,
            description: String,
            podcasts: List<Podcast>,
            date: Date,
            serverSecret: String,
        ) = podcastListUrl.await()

        override suspend fun openPodcastList(listId: String) = PodcastList(
            title = "",
            description = "",
            podcasts = emptyList(),
            date = null,
            hash = null,
        )

        override fun extractShareListIdFromWebUrl(webUrl: String) = ""
    }

    private class FakeSharingClient : StorySharingClient {
        override suspend fun shareStory(request: SharingRequest): SharingResponse {
            return SharingResponse(
                isSuccessful = true,
                feedbackMessage = null,
                error = null,
            )
        }
    }

    private class FakeAccessibilityManager(val isTalkBackEnabled: Boolean) : AccessibilityManager {
        override val isTalkBackOnFlow: StateFlow<Boolean>
            get() = MutableStateFlow(isTalkBackEnabled)

        override fun startListening() {}
        override fun stopListening() {}
    }
}
