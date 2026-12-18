package au.com.shiftyjelly.pocketcasts.repositories.opml

import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import java.time.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Review rounds 2–3: podcasts imported at step 5 count as step-5 picks, so the
 * step-7 chosen episode comes from the import — via the in-app URL import AND
 * the deep-link "open the file in Auris" path. The import merges what it
 * subscribed with the picks already recorded earlier in the flow, and only
 * records while the intro flow is still in progress.
 */
class OpmlImportPicksTest {

    @Test
    fun `imported podcasts join the existing picks`() {
        val merged = StepFivePickRecorder(mock(), mock()).mergedPicks(
            current = "aaa,bbb",
            imported = listOf("ccc", "ddd"),
        )
        assertEquals("aaa,bbb,ccc,ddd", merged)
    }

    @Test
    fun `overlapping podcasts are recorded once`() {
        val merged = StepFivePickRecorder(mock(), mock()).mergedPicks(
            current = "aaa,bbb",
            imported = listOf("bbb", "ccc", "bbb"),
        )
        assertEquals("aaa,bbb,ccc", merged)
    }

    @Test
    fun `import without earlier picks records only the import`() {
        val merged = StepFivePickRecorder(mock(), mock()).mergedPicks(
            current = "",
            imported = listOf("ccc", "ddd"),
        )
        assertEquals("ccc,ddd", merged)
    }

    @Test
    fun `import with no subscriptions leaves the picks alone`() {
        val merged = StepFivePickRecorder(mock(), mock()).mergedPicks(
            current = "aaa",
            imported = emptyList(),
        )
        assertEquals("aaa", merged)
    }

    @Test
    fun `with the flag the picks become the subscriptions`() {
        val subscriptions = listOf(
            PodcastUuidHolder("sub-1"),
            PodcastUuidHolder("sub-2"),
            PodcastUuidHolder("sub-3"),
        )
        val podcastManager = mock<PodcastManager>()
        whenever(podcastManager.findSubscribedBlocking()).thenReturn(subscriptions.map { it.podcast })
        val picks = FakePickSetting("")
        val settings = mock<Settings>()
        whenever(settings.onboardingStepFivePodcastUuids).thenReturn(picks)

        StepFivePickRecorder(podcastManager, settings).record()

        assertEquals("sub-1,sub-2,sub-3", picks.written)
    }

    @Test
    fun `recording keeps the picks already made earlier in the flow`() {
        val podcastManager = mock<PodcastManager>()
        whenever(podcastManager.findSubscribedBlocking()).thenReturn(listOf(PodcastUuidHolder("sub-1").podcast))
        val picks = FakePickSetting("picked-earlier")
        val settings = mock<Settings>()
        whenever(settings.onboardingStepFivePodcastUuids).thenReturn(picks)

        StepFivePickRecorder(podcastManager, settings).record()

        assertEquals("picked-earlier,sub-1", picks.written)
    }

    @Test
    fun `deep-link import records picks while the intro flow is in progress`() {
        assertTrue(OpmlImportTask.shouldRecordOnboardingPicks(storedIntroStep = "PickSomething", onboardingDone = false))
        assertTrue(OpmlImportTask.shouldRecordOnboardingPicks(storedIntroStep = "Account", onboardingDone = false))
    }

    @Test
    fun `deep-link import does not record picks once onboarding is done, even with a step left behind`() {
        // Closing or backing out of step 6 exits without clearing the saved
        // intro step; the completed-onboarding flag is what rules this out.
        assertFalse(OpmlImportTask.shouldRecordOnboardingPicks(storedIntroStep = "Account", onboardingDone = true))
    }

    @Test
    fun `deep-link import does not record picks without a saved intro step`() {
        assertFalse(OpmlImportTask.shouldRecordOnboardingPicks(storedIntroStep = "", onboardingDone = false))
    }
}

/** A UserSetting whose writes are observable: `UserSetting.Mock.set` is a no-op. */
private class FakePickSetting(initial: String) : UserSetting<String>(
    sharedPrefKey = "picks",
    sharedPrefs = mock(),
) {
    var written: String = initial
    override fun get(): String = written
    override fun persist(value: String, commit: Boolean) { written = value }
    override fun set(value: String, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) { written = value }
}

/** Minimal holder: builds a subscribed podcast with just a uuid. */
private class PodcastUuidHolder(uuid: String) {
    val podcast = Podcast(uuid = uuid, isSubscribed = true)
}
