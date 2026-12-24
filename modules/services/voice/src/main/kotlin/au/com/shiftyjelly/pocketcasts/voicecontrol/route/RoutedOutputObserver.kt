package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

/**
 * The bridge between a live stream's routed output and the route monitor.
 *
 * The monitor cannot ask a player it does not own, and it must not guess: whichever stream is actually
 * sounding is the one whose routing is the answer. A player publishes what its platform stream reports
 * here, and the monitor reads it. When nothing is publishing — no stream, an idle stream, or one that
 * cannot report — the value is null and the monitor reports [AudioRoute.Unknown] rather than falling
 * back to what is merely *available*.
 *
 * A single slot is deliberate: one route is sounding at a time by construction, and a scope token lets a
 * retiring player clear only its own observation, so a replaced stream cannot leave a stale route behind
 * for its successor.
 */
@Singleton
class RoutedOutputObserver @Inject constructor() {
    private val holders = AtomicInteger(0)
    private val claimHolders = AtomicInteger(0)

    /**
     * Serialises publication against release.
     *
     * Publication is a check-then-write and release is a check-then-clear, so without a shared lock a
     * release can land between publication's two steps: it clears the route, and the write then
     * reinstates it, leaving a route published by a claim that is no longer held.
     */
    private val publishLock = java.util.concurrent.locks.ReentrantLock()

    @Volatile
    private var type: Int? = null

    /**
     * Invoked after the observed type changes (a publication or a release), outside the
     * publication lock. The route monitor registers one: the slot's value returning — or
     * leaving — is the event that re-reads the route, because no platform callback fires
     * when a stream merely starts or stops reporting its routing (the Pixel incident:
     * an Unknown route stuck until an unrelated audio event arrived).
     */
    internal var onChange: (() -> Unit)? = null

    private fun notifyChanged() {
        try {
            onChange?.invoke()
        } catch (e: Exception) {
            // A listener failure must not break the publication path, but it must not
            // vanish either: log it so it is visible in the field.
            Timber.w(e, "[RoutedOutputObserver] route change listener failed")
        }
    }

    /** The routed output type, or null when no live stream is reporting one. */
    fun current(): Int? = type

    /**
     * Whether a stream currently holds the observation. A holder may legitimately have no type to
     * report (an idle stream), so this is a separate question from [current] and lets a test assert the
     * claim lifecycle without a device.
     */
    internal fun holdsAClaim(): Boolean = claimHolders.get() > 0

    /**
     * Runs [block] while holding the publication boundary.
     *
     * Lets a test arrange the interleaving it is about instead of hoping for it: a caller inside the
     * boundary can start a concurrent publication or release and observe that it cannot complete,
     * which is the property that stops a release landing between a publication's check and its write.
     */
    internal fun runSerialisedForTest(block: () -> Unit) {
        publishLock.lock()
        try {
            block()
        } finally {
            publishLock.unlock()
        }
    }

    /**
     * Claims the observation for a stream and returns [ObservedRoute] to publish through.
     *
     * Each claim gets its own token, so [ObservedRoute.clear] from a superseded stream is ignored rather
     * than erasing the route its replacement has since reported.
     */
    fun observe(): ObservedRoute {
        // Claiming takes the same boundary as publication and release. Without it a claim can be
        // minted between a release's ownership check and its write of null, so the successor's token
        // and the retiring claim's token both act on a slot neither exclusively owns.
        publishLock.lock()
        try {
            val mine = holders.incrementAndGet()
            claimHolders.incrementAndGet()
            return ObservedRoute(mine)
        } finally {
            publishLock.unlock()
        }
    }

    /** Withdraws the claim only if it is still the current one and still live. */
    private fun releaseClaim(claim: ObservedRoute) {
        var notify = false
        publishLock.lock()
        try {
            if (claim.token != holders.get()) return
            // A release is idempotent per claimed state: the bit flips once, so stop() followed by
            // release() cannot decrement twice, while a later session re-takes the same claim.
            if (!claim.active.compareAndSet(true, false)) return
            claimHolders.decrementAndGet()
            notify = type != null
            type = null
        } finally {
            publishLock.unlock()
        }
        if (notify) notifyChanged()
    }

    inner class ObservedRoute internal constructor(private val mine: Int) {
        /** The stream's ownership token, compared against [holders] to reject a superseded stream. */
        internal val token: Int get() = mine

        /**
         * Whether this claim is currently held. One bit per claim, which gives both properties the
         * lifecycle needs: a release is idempotent per claimed state (not per token), and a claim is
         * reusable across sessions — publish, clear, publish again, clear again — because clearing
         * ends the session rather than spending the claim forever.
         */
        internal val active = java.util.concurrent.atomic.AtomicBoolean(true)

        /** Publishes where this stream's output is routed. Null when the stream cannot report. */
        fun publish(device: AudioDeviceInfo?) = publishType(device?.type)

        /**
         * The same publication by type, so a test can exercise the holder's contract without an
         * `AudioDeviceInfo`, which cannot be constructed off a device.
         */
        internal fun publishType(routedType: Int?) {
            // Ownership, liveness and the write are one step under the observer's lock, so a release
            // cannot land between the check and the write. Checking then writing separately leaves a
            // window in which a release clears `type` and the write then resurrects it -- a route
            // outliving its claim, reached by a race rather than by a missing call.
            var changed = false
            publishLock.lock()
            try {
                if (!active.get()) return
                if (token != holders.get()) return
                changed = type != routedType
                type = routedType
            } finally {
                publishLock.unlock()
            }
            // Outside the lock: the monitor's synchronous route read (AudioManager IPC, the
            // grace close) must not run while the lock blocks every claim, publish and clear.
            if (changed) notifyChanged()
        }

        /** Whether this claim still owns the slot (no later [observe] has superseded it). */
        internal fun isStillCurrent(): Boolean = active.get() && token == holders.get()

        /** Stops publishing. Only effective while this stream is still the current one. */
        fun clear() = releaseClaim(this)
    }
}
