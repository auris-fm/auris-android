package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

/**
 * The current route's reported output latency in ms, re-read on every read so a route change
 * re-anchors without state; null when the route reports none. Its own type so the dependency
 * graph can tell it apart from the other clock-like providers.
 */
fun interface RouteOutputLatencyMs {
    fun currentMs(): Long?
}
