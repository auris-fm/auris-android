package au.com.shiftyjelly.pocketcasts.repositories.playback

/**
 * The playing stream's routed output, as the voice module's route monitor reads it.
 *
 * The monitor's route read can legitimately answer Unknown — no live routed stream it knows of,
 * no selected communication device, no open SCO link — and the platform fires no callback when
 * the missing evidence returns: the device list has not changed, so the audio-device callback
 * stays silent. The main player is the one component that KNOWS where its audio is going, so it
 * publishes the routed output type here when playback starts and clears it when it stops; the
 * voice-side implementation feeds the route monitor, which re-reads the route the moment the
 * fact arrives (the task-65 incident: an Unknown route stuck for 36 minutes because nothing
 * re-read it after a SCO teardown's transient answer).
 *
 * Defined in `repositories` because the publisher is the player; the implementation lives in
 * the voice module next to the monitor it feeds, bound in its DI module.
 */
interface RoutedOutputPublication {
    /** Publishes the routed output type of the playing stream; null clears the publication. */
    fun publish(routedType: Int?)
}

/** The test/no-op implementation: publishes nowhere. */
class NoRoutedOutputPublication : RoutedOutputPublication {
    override fun publish(routedType: Int?) = Unit
}
