package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputPublication
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Feeds the main player's routed output into [RoutedOutputObserver], the slot the route
 * monitor reads. The claim is taken lazily and kept: claims are reusable across sessions
 * (publish, clear, publish again), and a release clears the slot's value without spending
 * the claim forever.
 */
@Singleton
class RoutedOutputPublicationAdapter @Inject constructor(
    private val observer: RoutedOutputObserver,
) : RoutedOutputPublication {
    private val claim by lazy { observer.observe() }

    @Synchronized
    override fun publish(routedType: Int?) {
        if (routedType == null) {
            claim.clear()
        } else {
            claim.publishType(routedType)
        }
    }
}
