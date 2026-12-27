package au.com.shiftyjelly.pocketcasts.ui

import au.com.shiftyjelly.pocketcasts.deeplink.DeepLink
import au.com.shiftyjelly.pocketcasts.deeplink.PairDeviceDeepLink
import au.com.shiftyjelly.pocketcasts.deeplink.PromoCodeDeepLink
import au.com.shiftyjelly.pocketcasts.deeplink.ReferralsDeepLink
import au.com.shiftyjelly.pocketcasts.deeplink.ShowPodcastDeepLink
import au.com.shiftyjelly.pocketcasts.deeplink.UpgradeAccountDeepLink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A link that points at a Pocket Casts account flow must not open that flow.
 *
 * Device pairing, upgrading, promo codes and referral guest passes all answer to the Pocket Casts
 * account: its device-code flow, its subscriptions, its codes, its guest passes. The account
 * service has none of them, so the old screens could only fail -- or, worse, sign the user into
 * Pocket Casts to reach them.
 *
 * The links themselves stay recognised: they are declared in the manifest, and an old link should
 * not be an error or a dead end. They land in the app instead.
 */
class RetiredAccountDeepLinksTest {

    private val retired: List<DeepLink> = listOf(
        PairDeviceDeepLink(userCode = "ABC123"),
        UpgradeAccountDeepLink,
        PromoCodeDeepLink(code = "FREEPLUS"),
        ReferralsDeepLink(code = "guest-pass"),
    )

    @Test
    fun `every retired account link lands in the app`() {
        retired.forEach { link ->
            assertTrue(
                "${link::class.simpleName} must not open its retired screen",
                MainActivity.isRetiredAccountDeepLink(link),
            )
        }
    }

    @Test
    fun `ordinary links are untouched`() {
        // The classification must not swallow links the app still serves: podcasts, episodes,
        // filters and the settings shortcuts all route to their own screens.
        assertFalse(
            MainActivity.isRetiredAccountDeepLink(ShowPodcastDeepLink(podcastUuid = "uuid", sourceView = null)),
        )
    }
}
