package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputPublication
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Feeds the main player's routed output into [RoutedOutputObserver], the slot the route
 * monitor reads.
 *
 * The claim is kept and reused while it is still the current one: a pause publishes
 * `null` through the claim (withdrawing the value without spending the claim), and the
 * next playback publishes again. If another stream has claimed the slot in the meantime
 * (CloudAudioPlayer observes per answer), the stale claim is dropped and a fresh one is
 * taken on the next publish — otherwise every publish after a supersession would be
 * silently rejected.
 */
@Singleton
class RoutedOutputPublicationAdapter @Inject constructor(
    private val observer: RoutedOutputObserver,
) : RoutedOutputPublication {
    private var claim: RoutedOutputObserver.ObservedRoute? = null

    @Synchronized
    override fun publish(routedType: Int?) {
        val existing = claim
        if (routedType == null) {
            // A clear applies only to a claim that is still ours: if another stream has
            // taken the slot since, its value is not ours to withdraw.
            if (existing != null && existing.isStillCurrent()) {
                existing.publishType(null)
            }
            return
        }
        val current = existing?.takeIf { it.isStillCurrent() } ?: observer.observe().also { claim = it }
        current.publishType(routedType)
    }
}
