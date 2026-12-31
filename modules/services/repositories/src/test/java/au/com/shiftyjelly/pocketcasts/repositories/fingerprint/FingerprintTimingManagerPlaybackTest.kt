package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkInfo
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.models.to.Chapter
import au.com.shiftyjelly.pocketcasts.models.to.ChapterOrigin
import au.com.shiftyjelly.pocketcasts.models.to.Chapters
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState
import au.com.shiftyjelly.pocketcasts.repositories.podcast.ChapterManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.GeneratedChaptersFixture
import au.com.shiftyjelly.pocketcasts.repositories.podcast.testSubscription
import au.com.shiftyjelly.pocketcasts.sharedtest.InMemoryFeatureFlagRule
import au.com.shiftyjelly.pocketcasts.utils.featureflag.Feature
import au.com.shiftyjelly.pocketcasts.utils.featureflag.FeatureFlag
import au.com.shiftyjelly.pocketcasts.utils.fingerprint.FingerprintDecodePolicy
import au.com.shiftyjelly.pocketcasts.utils.fingerprint.FingerprintPolicy
import com.automattic.eventhorizon.GeneratedChaptersDownloadTriggerType
import dagger.Lazy
import java.util.Date
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FingerprintTimingManagerPlaybackTest {
    @get:Rule
    val featureFlagRule = InMemoryFeatureFlagRule()

    private val episode = PodcastEpisode(
        uuid = "episode-uuid",
        publishedDate = Date(),
        duration = 600.0,
        downloadUrl = "https://example.com/episode.mp3",
        podcastUuid = "podcast-uuid",
    )

    private val generatedChapters = Chapters(
        listOf(
            Chapter(
                title = "Generated",
                startTime = 0.seconds,
                endTime = 60.seconds,
                index = 0,
                uiIndex = 1,
                origin = ChapterOrigin.Generated,
            ),
        ),
    )

    private val playbackState = MutableStateFlow(PlaybackState())
    private val warnOnMeteredNetwork = MutableStateFlow(false)
    private val isActiveNetworkMetered = MutableStateFlow(false)

    private lateinit var referenceRetriever: FingerprintReferenceRetriever
    private lateinit var fixture: GeneratedChaptersFixture

    @Before
    fun setUp() {
        FeatureFlag.setEnabled(Feature.SYNCED_TRANSCRIPTS, true)
        FeatureFlag.setEnabled(Feature.GENERATED_CHAPTERS, true)
        referenceRetriever = mock {
            on { loadCachedReference(any()) } doReturn null
            on { fetchReferenceData(any(), any(), any(), any()) } doReturn FingerprintReferenceRetriever.FetchResult.NotFound
        }
    }

    @Test
    fun `the upstream transcript flag does not gate playback preparation`() {
        // The cloud assistant answers about "this moment" from the episode's fingerprint, and the
        // trigger is "on playback start" (cloud-ingestion.md) — not Pocket Casts' transcript screen.
        // Ridding our path of Feature.SYNCED_TRANSCRIPTS is what this pins: with the flag OFF, a
        // debug or release build must still prepare the episode, which is what upstream builds did
        // before the flag existed. Registration used to die here, so staging ingestion stopped the
        // day the flag resolved false.
        FeatureFlag.setEnabled(Feature.SYNCED_TRANSCRIPTS, false)
        referenceRetriever = mock {
            on { loadCachedReference(any()) } doReturn null
            on { fetchReferenceData(any(), any(), any(), any()) } doReturn FingerprintReferenceRetriever.FetchResult.NotFound
        }
        createManager(GeneratedChaptersFixture(initialSubscription = testSubscription(SubscriptionTier.Plus)))

        play(generatedChapters)

        verifyFetch()
    }

    @Test
    fun `a free user's playback still registers the episode for the assistant`() {
        // The assistant answers "where am I" for every listener, not only Plus subscribers
        // (spec ruling). Upstream's generated-chapters gate stays as it is; our own playback
        // trigger registers the episode regardless of subscription or chapters.
        createManager(GeneratedChaptersFixture(initialSubscription = null))

        play(Chapters())

        verifyFetch()
    }

    @Test
    fun `an episode without generated chapters still registers for the assistant`() {
        createManager(GeneratedChaptersFixture(initialSubscription = testSubscription(SubscriptionTier.Plus)))

        play(Chapters())

        verifyFetch()
    }

    @Test
    fun `a metered network the listener asked to be warned about still blocks registration`() {
        // The one guard that survives from upstream's playback gate: a metered network the user
        // asked to be warned about must not be used for this.
        warnOnMeteredNetwork.value = true
        isActiveNetworkMetered.value = true
        createManager(GeneratedChaptersFixture(initialSubscription = null))

        play(Chapters())

        verifyNoFetch()
    }

    @Test
    fun `Plus user who shows generated chapters fetches the reference on playback`() {
        createManager(GeneratedChaptersFixture(initialSubscription = testSubscription(SubscriptionTier.Plus)))

        play(generatedChapters)

        verifyFetch()
    }

    @Test
    fun `does not fetch the reference on playback over a metered network when the user asked to be warned`() {
        warnOnMeteredNetwork.value = true
        isActiveNetworkMetered.value = true
        createManager(GeneratedChaptersFixture())

        play(generatedChapters)

        verifyNoFetch()
    }

    @Test
    fun `fetches the reference on playback over a metered network by default`() {
        isActiveNetworkMetered.value = true
        createManager(GeneratedChaptersFixture())

        play(generatedChapters)

        verifyFetch()
    }

    @Test
    fun `open transcript asks again for a free user when nothing is preparing`() {
        // Playback start now registers for everyone, so the transcript view's own ask only shows
        // up when playback has not prepared (a metered network the listener asked to be warned
        // about). That keeps upstream's transcript-view trigger working unchanged.
        warnOnMeteredNetwork.value = true
        isActiveNetworkMetered.value = true
        val manager = createManager(GeneratedChaptersFixture(initialSubscription = null))
        play(generatedChapters)
        verifyNoFetch()

        manager.onTranscriptShown(episode.uuid)

        verifyFetch(GeneratedChaptersDownloadTriggerType.TranscriptView)
    }

    @Test
    fun `hiding generated chapters mid-episode keeps the transcript preparation`() {
        val manager = createManager(GeneratedChaptersFixture())
        play(generatedChapters)
        awaitState(manager) { it is FingerprintTimingManager.State.Unavailable }
        manager.onTranscriptShown(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)

        fixture.showGeneratedChaptersFlow.value = false
        play(generatedChapters)
        Thread.sleep(NO_FETCH_WAIT_MS)

        assertTrue(manager.state is FingerprintTimingManager.State.Unavailable)
    }

    @Test
    fun `closing the transcript keeps a chat quote preparation when playback registration is blocked`() {
        val manager = createManager(GeneratedChaptersFixture())
        play(generatedChapters)
        // Let the playback-triggered preparation settle before the chat quote arrives: until it
        // reaches Preparing the manager still reports Idle, and a trigger call in that window
        // starts a second preparation of its own.
        awaitState(manager) { it is FingerprintTimingManager.State.Unavailable }

        // With registration blocked from here on, dismissing the transcript resets to Idle
        // unless the chat quote trigger was retained, so the final assert needs the retention.
        warnOnMeteredNetwork.value = true
        isActiveNetworkMetered.value = true
        manager.onChatQuoteShown(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)
        manager.onTranscriptShown(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)

        manager.onTranscriptDismissed(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)

        assertTrue(manager.state is FingerprintTimingManager.State.Unavailable)
    }

    @Test
    fun `closing the transcript keeps the playback preparation when registration is allowed`() {
        val manager = createManager(GeneratedChaptersFixture())
        play(generatedChapters)
        // Wait for the playback-triggered preparation to settle first: a trigger that arrives
        // while it is still starting (state still Idle) starts a second preparation of its own.
        awaitState(manager) { it is FingerprintTimingManager.State.Unavailable }
        manager.onTranscriptShown(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)

        manager.onTranscriptDismissed(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)

        assertTrue(manager.state is FingerprintTimingManager.State.Unavailable)
    }

    @Test
    fun `hiding generated chapters mid-episode keeps the chat quote preparation`() {
        val manager = createManager(GeneratedChaptersFixture())
        play(generatedChapters)
        awaitState(manager) { it is FingerprintTimingManager.State.Unavailable }
        manager.onChatQuoteShown(episode.uuid)
        Thread.sleep(NO_FETCH_WAIT_MS)

        fixture.showGeneratedChaptersFlow.value = false
        play(generatedChapters)
        Thread.sleep(NO_FETCH_WAIT_MS)

        assertTrue(manager.state is FingerprintTimingManager.State.Unavailable)
    }

    @Test
    fun `on-demand resolve fetches the reference with the caller's trigger`() {
        val manager = createManager(GeneratedChaptersFixture())

        runBlocking {
            manager.resolvePlaybackTime(episode, 30.seconds, GeneratedChaptersDownloadTriggerType.ChapterTap)
        }

        verifyBlocking(referenceRetriever) {
            fetchReferenceData(any(), eq("podcast-uuid"), eq(episode.uuid), eq(GeneratedChaptersDownloadTriggerType.ChapterTap))
        }
    }

    private fun createManager(fixture: GeneratedChaptersFixture): FingerprintTimingManager {
        this.fixture = fixture
        val playbackManager = mock<PlaybackManager> {
            on { playbackStateFlow } doReturn playbackState
            on { getCurrentEpisode() } doReturn episode
            on { isPlaybackRemote() } doReturn false
        }
        val warnSetting = mock<UserSetting<Boolean>>()
        whenever(warnSetting.value).thenAnswer { warnOnMeteredNetwork.value }
        val settings = mock<Settings>(defaultAnswer = RETURNS_DEEP_STUBS)
        whenever(settings.warnOnMeteredNetwork).thenReturn(warnSetting)
        whenever(settings.cacheEntirePlayingEpisode.value).thenReturn(false)
        return FingerprintTimingManager(
            playbackManager = playbackManager,
            referenceRetriever = referenceRetriever,
            eventHorizon = mock(),
            context = context(),
            chapterManager = Lazy { mock<ChapterManager> { on { hasGeneratedChapters(any()) } doReturn true } },
            settings = settings,
            dataSourceFactory = Lazy { mock() },
            pcmTap = mock(),
            cloudConfig = org.mockito.kotlin.mock<SharedPreferencesCloudConfig> { on { baseUrl() } doReturn "" },
            cloudFetcher = mock(),
            cloudReferenceStore = mock(),
            decodePolicy = mock<FingerprintDecodePolicy> { on { current() } doReturn FingerprintPolicy.PLATFORM },
            generatedChaptersAvailability = fixture.availability,
        )
    }

    @Suppress("DEPRECATION")
    private fun context(): Context {
        val networkInfo = mock<NetworkInfo> {
            on { isConnected } doReturn true
            on { isAvailable } doReturn true
        }
        val connectivityManager = mock<ConnectivityManager> {
            on { activeNetworkInfo } doReturn networkInfo
        }
        whenever(connectivityManager.isActiveNetworkMetered).thenAnswer { isActiveNetworkMetered.value }
        val packageManager = mock<PackageManager> {
            on { getApplicationInfo(anyOrNull<String>(), any<Int>()) } doReturn ApplicationInfo()
        }
        return mock {
            on { this.packageManager } doReturn packageManager
            on { packageName } doReturn "au.com.shiftyjelly.pocketcasts.test"
            on { getSystemService(Context.CONNECTIVITY_SERVICE) } doReturn connectivityManager
        }
    }

    private fun play(chapters: Chapters) {
        playbackState.value = PlaybackState(
            state = PlaybackState.State.PLAYING,
            episodeUuid = episode.uuid,
            positionMs = playbackState.value.positionMs + 1_000,
            chapters = chapters,
        )
    }

    private fun verifyFetch(trigger: GeneratedChaptersDownloadTriggerType = GeneratedChaptersDownloadTriggerType.Playback) {
        verifyBlocking(referenceRetriever, timeout(VERIFY_TIMEOUT_MS)) {
            fetchReferenceData(any(), any(), any(), eq(trigger))
        }
    }

    private fun verifyNoFetch() {
        Thread.sleep(NO_FETCH_WAIT_MS)
        verifyBlocking(referenceRetriever, never()) { fetchReferenceData(any(), any(), any(), any()) }
    }

    private fun awaitState(manager: FingerprintTimingManager, predicate: (FingerprintTimingManager.State) -> Boolean) {
        runBlocking {
            withTimeout(VERIFY_TIMEOUT_MS) { manager.stateFlow.first(predicate) }
        }
    }

    private companion object {
        const val VERIFY_TIMEOUT_MS = 2_000L
        const val NO_FETCH_WAIT_MS = 300L
    }
}
