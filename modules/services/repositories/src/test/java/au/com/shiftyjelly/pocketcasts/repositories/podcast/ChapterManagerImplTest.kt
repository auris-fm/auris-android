package au.com.shiftyjelly.pocketcasts.repositories.podcast

import app.cash.turbine.test
import au.com.shiftyjelly.pocketcasts.models.db.dao.ChapterDao
import au.com.shiftyjelly.pocketcasts.models.entity.ChapterIndices
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.models.to.Chapter
import au.com.shiftyjelly.pocketcasts.models.to.ChapterOrigin
import au.com.shiftyjelly.pocketcasts.models.to.Chapters
import au.com.shiftyjelly.pocketcasts.models.to.DbChapter
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager
import au.com.shiftyjelly.pocketcasts.sharedtest.InMemoryFeatureFlagRule
import au.com.shiftyjelly.pocketcasts.utils.featureflag.FeatureFlag
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.featureflag.Feature
import dagger.Lazy
import java.util.Date
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
<<<<<<< HEAD
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.any
=======
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ChapterManagerImplTest {
    @get:Rule
    val featureFlagRule = InMemoryFeatureFlagRule()

    private val chapterDao = mock<ChapterDao>()
    private val episodeManager = mock<EpisodeManager>()
    private val generatedChapters = GeneratedChaptersFixture()

    // Non-Phone platform keeps alignment off, so these tests observe the raw reference timeline.
    private val chapterManager = ChapterManagerImpl(
        chapterDao = chapterDao,
        episodeManager = episodeManager,
        fingerprintTimingManager = Lazy { mock<FingerprintTimingManager>() },
        appPlatform = AppPlatform.Automotive,
        generatedChaptersAvailability = generatedChapters.availability,
    )

    @Test
    fun `observe no chapters`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(emptyList()))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(Chapters(emptyList()), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe single chapter`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = "Title",
            imageUrl = "Image",
            url = "https://pocketcasts.com/",
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = Chapter(
                index = 0,
                uiIndex = 1,
                title = "Title",
                startTime = 0.milliseconds,
                endTime = 1.milliseconds,
                url = "https://pocketcasts.com/".toHttpUrl(),
                imagePath = "Image",
                selected = true,
            )
            assertEquals(Chapters(listOf(expected)), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapter origin`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = "Title",
            origin = ChapterOrigin.PodcastIndex,
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(ChapterOrigin.PodcastIndex, awaitItem().origin)

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe multiple chapters`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.003)
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = 1,
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 1,
                endTimeMs = 2,
                title = "Title 2",
            ),
            DbChapter(
                index = 3,
                episodeUuid = "id",
                startTimeMs = 2,
                endTimeMs = 3,
                title = "Title 3",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 0,
                    uiIndex = 1,
                    title = "Title 1",
                    startTime = 0.milliseconds,
                    endTime = 1.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 1,
                    uiIndex = 2,
                    title = "Title 2",
                    startTime = 1.milliseconds,
                    endTime = 2.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 3,
                    uiIndex = 3,
                    title = "Title 3",
                    startTime = 2.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapter without title`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = null,
            imageUrl = "Image",
            url = "https://pocketcasts.com/",
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = Chapter(
                index = 0,
                uiIndex = 1,
                title = "",
                startTime = 0.milliseconds,
                endTime = 1.milliseconds,
                url = "https://pocketcasts.com/".toHttpUrl(),
                imagePath = "Image",
                selected = true,
            )
            assertEquals(Chapters(listOf(expected)), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapter without image URL`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = "Title",
            imageUrl = null,
            url = "https://pocketcasts.com/",
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = Chapter(
                index = 0,
                uiIndex = 1,
                title = "Title",
                startTime = 0.milliseconds,
                endTime = 1.milliseconds,
                url = "https://pocketcasts.com/".toHttpUrl(),
                imagePath = null,
                selected = true,
            )
            assertEquals(Chapters(listOf(expected)), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapter without URL`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = "Title",
            imageUrl = "Image",
            url = null,
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = Chapter(
                index = 0,
                uiIndex = 1,
                title = "Title",
                startTime = 0.milliseconds,
                endTime = 1.milliseconds,
                url = null,
                imagePath = "Image",
                selected = true,
            )
            assertEquals(Chapters(listOf(expected)), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapter with invalid URL`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = "Title",
            imageUrl = "Image",
            url = "Invalid Url",
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = Chapter(
                index = 0,
                uiIndex = 1,
                title = "Title",
                startTime = 0.milliseconds,
                endTime = 1.milliseconds,
                url = null,
                imagePath = "Image",
                selected = true,
            )
            assertEquals(Chapters(listOf(expected)), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe deselected chapters`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.004, deselectedChapters = ChapterIndices(listOf(0, 3)))
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = 1,
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 1,
                endTimeMs = 2,
                title = "Title 2",
            ),
            DbChapter(
                index = 2,
                episodeUuid = "id",
                startTimeMs = 2,
                endTimeMs = 3,
                title = "Title 3",
            ),
            DbChapter(
                index = 3,
                episodeUuid = "id",
                startTimeMs = 3,
                endTimeMs = 4,
                title = "Title 4",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 0,
                    uiIndex = 1,
                    title = "Title 1",
                    startTime = 0.milliseconds,
                    endTime = 1.milliseconds,
                    selected = false,
                ),
                Chapter(
                    index = 1,
                    uiIndex = 2,
                    title = "Title 2",
                    startTime = 1.milliseconds,
                    endTime = 2.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 2,
                    uiIndex = 3,
                    title = "Title 3",
                    startTime = 2.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 3,
                    uiIndex = 4,
                    title = "Title 4",
                    startTime = 3.milliseconds,
                    endTime = 4.milliseconds,
                    selected = false,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapters with unknown end timestamps`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.003)
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = null,
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 1,
                endTimeMs = 2,
                title = "Title 2",
            ),
            DbChapter(
                index = 2,
                episodeUuid = "id",
                startTimeMs = 2,
                endTimeMs = null,
                title = "Title 3",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 0,
                    uiIndex = 1,
                    title = "Title 1",
                    startTime = 0.milliseconds,
                    endTime = 1.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 1,
                    uiIndex = 2,
                    title = "Title 2",
                    startTime = 1.milliseconds,
                    endTime = 2.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 2,
                    uiIndex = 3,
                    title = "Title 3",
                    startTime = 2.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapters with invalid timestamps`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.003)
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = 3, // end time is larger than next start time
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 2,
                endTimeMs = 3,
                title = "Title 2",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 0,
                    uiIndex = 1,
                    title = "Title 1",
                    startTime = 0.milliseconds,
                    endTime = 2.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 1,
                    uiIndex = 2,
                    title = "Title 2",
                    startTime = 2.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapter selection changes`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.001)
        val episodesFlow = MutableStateFlow(episode)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 0,
            endTimeMs = 1,
            title = "Title",
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(episodesFlow)

        chapterManager.observerChaptersForEpisode("id").test {
            val expectedSelected = Chapter(
                index = 0,
                uiIndex = 1,
                title = "Title",
                startTime = 0.milliseconds,
                endTime = 1.milliseconds,
                selected = true,
            )
            assertEquals(Chapters(listOf(expectedSelected)), awaitItem())

            episodesFlow.value = episode.copy(deselectedChapters = ChapterIndices(listOf(0)))

            val expectedNotSelected = expectedSelected.copy(selected = false)
            assertEquals(Chapters(listOf(expectedNotSelected)), awaitItem())

            cancel()
        }
    }

    @Test
    fun `observe chapters with 0 duration`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.003)
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = 0,
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 1,
                endTimeMs = 1,
                title = "Title 2",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 0,
                    uiIndex = 1,
                    title = "Title 1",
                    startTime = 0.milliseconds,
                    endTime = 1.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 1,
                    uiIndex = 2,
                    title = "Title 2",
                    startTime = 1.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe chapters with negative duration`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.003)
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = -2,
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 1,
                endTimeMs = 1,
                title = "Title 2",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 0,
                    uiIndex = 1,
                    title = "Title 1",
                    startTime = 0.milliseconds,
                    endTime = 1.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 1,
                    uiIndex = 2,
                    title = "Title 2",
                    startTime = 1.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `filter chapters with no duration`() = runBlocking {
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.003)
        val dbChapters = listOf(
            DbChapter(
                index = 0,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = 0,
                title = "Title 1",
            ),
            DbChapter(
                index = 1,
                episodeUuid = "id",
                startTimeMs = 0,
                endTimeMs = 0,
                title = "Title 2",
            ),
            DbChapter(
                index = 2,
                episodeUuid = "id",
                startTimeMs = 1,
                endTimeMs = 1,
                title = "Title 3",
            ),
            DbChapter(
                index = 3,
                episodeUuid = "id",
                startTimeMs = 2,
                endTimeMs = 2,
                title = "Title 4",
            ),
            DbChapter(
                index = 4,
                episodeUuid = "id",
                startTimeMs = 2,
                endTimeMs = 2,
                title = "Title 5",
            ),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val expected = listOf(
                Chapter(
                    index = 1,
                    uiIndex = 1,
                    title = "Title 2",
                    startTime = 0.milliseconds,
                    endTime = 1.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 2,
                    uiIndex = 2,
                    title = "Title 3",
                    startTime = 1.milliseconds,
                    endTime = 2.milliseconds,
                    selected = true,
                ),
                Chapter(
                    index = 4,
                    uiIndex = 3,
                    title = "Title 5",
                    startTime = 2.milliseconds,
                    endTime = 3.milliseconds,
                    selected = true,
                ),
            )
            assertEquals(Chapters(expected), awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `align translates generated chapter times`() {
        val chapters = Chapters(
            listOf(
                Chapter(title = "A", startTime = 0.seconds, endTime = 10.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Generated),
                Chapter(title = "B", startTime = 10.seconds, endTime = 20.seconds, index = 1, uiIndex = 2, origin = ChapterOrigin.Generated),
            ),
        )

        // Simulate a 30s ad inserted before playback: every reference time shifts later by 30s.
        val aligned = ChapterManagerImpl.alignGeneratedChapters(chapters) { it + 30.seconds }

        assertEquals(
            Chapters(
                listOf(
                    Chapter(title = "A", startTime = 30.seconds, endTime = 40.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Generated),
                    Chapter(title = "B", startTime = 40.seconds, endTime = 50.seconds, index = 1, uiIndex = 2, origin = ChapterOrigin.Generated),
                ),
            ),
            aligned,
        )
    }

    @Test
    fun `align leaves embedded chapters untouched`() {
        val chapters = Chapters(
            listOf(
                Chapter(title = "Embedded", startTime = 0.seconds, endTime = 10.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Unknown),
                Chapter(title = "Generated", startTime = 10.seconds, endTime = 20.seconds, index = 1, uiIndex = 2, origin = ChapterOrigin.Generated),
            ),
        )

        val aligned = ChapterManagerImpl.alignGeneratedChapters(chapters) { it + 30.seconds }

        assertEquals(0.seconds, aligned[0].startTime)
        assertEquals(10.seconds, aligned[0].endTime)
        assertEquals(40.seconds, aligned[1].startTime)
        assertEquals(50.seconds, aligned[1].endTime)
    }

    @Test
    fun `align keeps original time when mapping returns null`() {
        val chapters = Chapters(
            listOf(
                Chapter(title = "A", startTime = 5.seconds, endTime = 15.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Generated),
            ),
        )

        val aligned = ChapterManagerImpl.alignGeneratedChapters(chapters) { null }

        assertEquals(5.seconds, aligned[0].startTime)
        assertEquals(15.seconds, aligned[0].endTime)
    }

    @Test
    fun `align drops collapsed chapters and re-derives uiIndex`() {
        val chapters = Chapters(
            listOf(
                Chapter(title = "A", startTime = 0.seconds, endTime = 10.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Generated),
                Chapter(title = "B", startTime = 10.seconds, endTime = 20.seconds, index = 1, uiIndex = 2, origin = ChapterOrigin.Generated),
            ),
        )

        // Collapse everything up to 10s onto a single instant; chapter A becomes zero-duration.
        val aligned = ChapterManagerImpl.alignGeneratedChapters(chapters) { time -> if (time <= 10.seconds) 10.seconds else time }

        assertEquals(1, aligned.size)
        assertEquals("B", aligned[0].title)
        assertEquals(1, aligned[0].index) // DB index preserved
        assertEquals(1, aligned[0].uiIndex) // UI index re-derived
    }

    @Test
    fun `align keeps the reference start time on translated generated chapters`() {
        val chapters = Chapters(
            listOf(
                Chapter(title = "A", startTime = 10.seconds, endTime = 20.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Generated, referenceStartTime = 10.seconds),
            ),
        )

        val aligned = ChapterManagerImpl.alignGeneratedChapters(chapters) { it + 30.seconds }

        assertEquals(40.seconds, aligned[0].startTime)
        assertEquals(10.seconds, aligned[0].referenceStartTime)
    }

    @Test
    fun `align returns chapters unchanged when none are generated`() {
        val chapters = Chapters(
            listOf(
                Chapter(title = "A", startTime = 0.seconds, endTime = 10.seconds, index = 0, uiIndex = 1, origin = ChapterOrigin.Unknown),
            ),
        )

        val aligned = ChapterManagerImpl.alignGeneratedChapters(chapters) { it + 30.seconds }

        assertEquals(chapters, aligned)
    }

    @Test
    fun `observe hides already-saved generated chapters when feature is off`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, false)
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)
        val dbChapters = listOf(
            DbChapter(index = 0, episodeUuid = "id", startTimeMs = 0, endTimeMs = 1, title = "Embedded", origin = ChapterOrigin.PodcastIndex),
            DbChapter(index = 1, episodeUuid = "id", startTimeMs = 1, endTimeMs = 2, title = "Generated", origin = ChapterOrigin.Generated),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val chapters = awaitItem()
            assertEquals(listOf("Embedded"), chapters.map { it.title })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe keeps generated chapters when feature is on`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)
        val dbChapters = listOf(
            DbChapter(index = 0, episodeUuid = "id", startTimeMs = 0, endTimeMs = 1, title = "Embedded", origin = ChapterOrigin.PodcastIndex),
            DbChapter(index = 1, episodeUuid = "id", startTimeMs = 1, endTimeMs = 2, title = "Generated", origin = ChapterOrigin.Generated),
        )

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(dbChapters))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            val chapters = awaitItem()
            assertEquals(listOf("Embedded", "Generated"), chapters.map { it.title })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe hides generated chapters when feature is on but the setting is off`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        generatedChapters.showGeneratedChaptersFlow.value = false
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(listOf("Embedded"), awaitItem().map { it.title })

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe re-emits when the generated chapters setting is toggled`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(listOf("Embedded", "Generated"), awaitItem().map { it.title })

            generatedChapters.showGeneratedChaptersFlow.value = false
            assertEquals(listOf("Embedded"), awaitItem().map { it.title })

            generatedChapters.showGeneratedChaptersFlow.value = true
            assertEquals(listOf("Embedded", "Generated"), awaitItem().map { it.title })

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe hides generated chapters from free users`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        generatedChapters.subscriptionFlow.value = null
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(listOf("Embedded"), awaitItem().map { it.title })

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe keeps generated chapters for Patron users`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        generatedChapters.subscriptionFlow.value = testSubscription(SubscriptionTier.Patron)
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(listOf("Embedded", "Generated"), awaitItem().map { it.title })

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe hides generated chapters when Plus lapses`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)

        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(listOf("Embedded", "Generated"), awaitItem().map { it.title })

            generatedChapters.subscriptionFlow.value = null
            assertEquals(listOf("Embedded"), awaitItem().map { it.title })

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe flags hidden generated chapters in the same emission`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)
        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(false, awaitItem().hasHiddenGeneratedChapters)

            generatedChapters.showGeneratedChaptersFlow.value = false
            val hidden = awaitItem()
            assertEquals(listOf("Embedded"), hidden.map { it.title })
            assertEquals(true, hidden.hasHiddenGeneratedChapters)

            generatedChapters.showGeneratedChaptersFlow.value = true
            assertEquals(false, awaitItem().hasHiddenGeneratedChapters)

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe does not flag hidden generated chapters without stored generated chapters`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        generatedChapters.showGeneratedChaptersFlow.value = false
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)
        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture.filterNot { it.origin == ChapterOrigin.Generated }))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(false, awaitItem().hasHiddenGeneratedChapters)

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observe does not flag hidden generated chapters while the feature is disabled`() = runBlocking {
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, false)
        generatedChapters.showGeneratedChaptersFlow.value = false
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 0.002)
        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(generatedChaptersFixture))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        chapterManager.observerChaptersForEpisode("id").test {
            assertEquals(false, awaitItem().hasHiddenGeneratedChapters)

            cancelAndIgnoreRemainingEvents()
        }
    }

    private val generatedChaptersFixture = listOf(
        DbChapter(index = 0, episodeUuid = "id", startTimeMs = 0, endTimeMs = 1, title = "Embedded", origin = ChapterOrigin.PodcastIndex),
        DbChapter(index = 1, episodeUuid = "id", startTimeMs = 1, endTimeMs = 2, title = "Generated", origin = ChapterOrigin.Generated),
    )

    @Test
    fun `a generated chapter past the last anchor keeps the ad offset the mapping already observed`() = runBlocking {
        // Chapter positions go through the same reference→playback read as the seek paths, so the
        // both-clocks bracket gate applies: a generated chapter past the last anchor is not covered
        // and cannot be interpolated. It must NOT fall back to its raw reference time either -- the
        // anchors already observed an ad, so the raw time would slide every later chapter marker
        // earlier by the length of the ads already played. The call site uses the estimate: the
        // reference time plus the offset the map has observed at the nearest covered point before.
        //
        // The map has observed a 60-second ad by playback 600 s (reference 540 s) and holds that
        // offset to its last anchor (reference 560 s / playback 620 s), with dense anchors on both
        // clocks around the ad. The chapter sits at reference 700 s -- past the last anchor.
        val entries = listOf(
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 100.0, referenceTime = 100.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 160.0, referenceTime = 104.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 600.0, referenceTime = 540.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 614.0, referenceTime = 554.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 620.0, referenceTime = 560.0),
        )
        // The episode must span the chapter: fixChapterTimestamps clamps chapter ends to the
        // episode duration and drops non-positive-duration chapters.
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 1200.0)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 700_000,
            endTimeMs = 760_000,
            title = "Past the last anchor",
            origin = ChapterOrigin.Generated,
        )
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))

        // PHONE platform, so the alignment path actually runs, and a REAL estimate: the manager's
        // snapshot is the anchor list above and the conversion delegates to the production function.
        // A call site that reads the COVERED conversion instead gets null here and would leave the
        // chapter on its raw reference time -- which is exactly the regression this test refuses.
        val fingerprint = mock<FingerprintTimingManager> {
            on { activeEpisodeUuid } doReturn "id"
            on { mappingSnapshot } doReturn entries
            on { referenceMappingSnapshot } doReturn entries
            on { mappingVersion } doReturn MutableStateFlow(1L)
        }
        whenever(fingerprint.estimatedPlaybackTimeMs(any(), any())).thenAnswer {
            FingerprintTimingManager.estimateUncovered(
                it.getArgument<Double>(0),
                it.getArgument(1),
            )
        }
        val phoneManager = ChapterManagerImpl(
            chapterDao = chapterDao,
            episodeManager = episodeManager,
            fingerprintTimingManager = Lazy { fingerprint },
            appPlatform = AppPlatform.Phone,
            generatedChaptersAvailability = generatedChapters.availability,
        )

        phoneManager.observerChaptersForEpisode("id").test {
            val chapter = awaitItem().toList().single()
            assertEquals(
                "a chapter past the last anchor is placed at raw reference time PLUS the observed " +
                    "60-second ad offset (start=${chapter.startTime})",
                760.seconds,
                chapter.startTime,
            )
            assertEquals(820.seconds, chapter.endTime)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the chapter alignment reads a reference-ordered snapshot`() = runBlocking {
        // `estimatedPlaybackTimeMs` binary-searches its entry list by REFERENCE time, so the call
        // site must hand it the reference-ordered snapshot. The playback-ordered one agrees only
        // while reference time strictly increases with playback time; a small backward reference
        // step breaks that, and the binary search then brackets against the wrong anchors and
        // misplaces the chapter. The two snapshots here carry the same three anchors but in their
        // production orders, and the anchor set diverges (playback 104 s holds reference 106 s,
        // playback 108 s holds reference 102 s). Read through the right list, reference 101 s sits
        // between the anchors adjacent in reference order -- (100 s -> 100 s) and (102 s -> 108 s)
        // -- and interpolates to playback 104 s; read through the playback-ordered list, the
        // reference-time binary search brackets (100,100)-(104,106) instead and lands at 101.3 s.
        val referenceOrdered = listOf(
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 100.0, referenceTime = 100.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 108.0, referenceTime = 102.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 104.0, referenceTime = 106.0),
        )
        val playbackOrdered = listOf(
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 100.0, referenceTime = 100.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 104.0, referenceTime = 106.0),
            FingerprintTimingManager.TimeMappingEntry(playbackTime = 108.0, referenceTime = 102.0),
        )
        val episode = PodcastEpisode("id", publishedDate = Date(), duration = 1200.0)
        val dbChapter = DbChapter(
            index = 0,
            episodeUuid = "id",
            startTimeMs = 101_000,
            endTimeMs = 121_000,
            title = "Between divergent anchors",
            origin = ChapterOrigin.Generated,
        )
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        whenever(chapterDao.observeChaptersForEpisode("id")).thenReturn(flowOf(listOf(dbChapter)))
        whenever(episodeManager.findEpisodeByUuidFlow("id")).thenReturn(flowOf(episode))
        val fingerprint = mock<FingerprintTimingManager> {
            on { activeEpisodeUuid } doReturn "id"
            on { mappingSnapshot } doReturn playbackOrdered
            on { referenceMappingSnapshot } doReturn referenceOrdered
            on { mappingVersion } doReturn MutableStateFlow(1L)
        }
        whenever(fingerprint.estimatedPlaybackTimeMs(any(), any())).thenAnswer {
            FingerprintTimingManager.estimateUncovered(
                it.getArgument<Double>(0),
                it.getArgument(1),
            )
        }
        val phoneManager = ChapterManagerImpl(
            chapterDao = chapterDao,
            episodeManager = episodeManager,
            fingerprintTimingManager = Lazy { fingerprint },
            appPlatform = AppPlatform.Phone,
            generatedChaptersAvailability = generatedChapters.availability,
        )

        phoneManager.observerChaptersForEpisode("id").test {
            val chapter = awaitItem().toList().single()
            assertEquals(
                "reference 101 s sits between the anchors adjacent in REFERENCE order and must " +
                    "interpolate to playback 104 s (start=${chapter.startTime})",
                104.seconds,
                chapter.startTime,
            )
            cancelAndIgnoreRemainingEvents()
        }
    }
}
