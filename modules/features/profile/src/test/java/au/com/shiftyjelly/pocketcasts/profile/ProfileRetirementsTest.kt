package au.com.shiftyjelly.pocketcasts.profile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the profile screen offers is what the account service can do.
 *
 * Everything on the retired list below answers to the Pocket Casts account: its rating store, its
 * file storage, its guest passes, its subscriptions. The account service has none of them, so a
 * row for any of them can only fail. They are removed outright rather than gated on a flag, because
 * a flag can be passed in as true and the row then comes back for a screen that cannot work.
 */
class ProfileRetirementsTest {

    private val visible = ProfileSection.visibleEntries()

    @Test
    fun `cloud files are not offered`() {
        // Pocket Casts file uploads: both the storage and the upload endpoint belong to the
        // Pocket Casts account, so the list would only ever be empty.
        assertFalse(ProfileSection.CloudFiles in visible)
    }

    @Test
    fun `the sections the app itself owns stay`() {
        // These are local to the app and its own sync, not to the Pocket Casts account.
        assertTrue(ProfileSection.Stats in visible)
        assertTrue(ProfileSection.Downloads in visible)
        assertTrue(ProfileSection.Starred in visible)
        assertTrue(ProfileSection.ListeningHistory in visible)
        assertTrue(ProfileSection.Help in visible)
    }
}
