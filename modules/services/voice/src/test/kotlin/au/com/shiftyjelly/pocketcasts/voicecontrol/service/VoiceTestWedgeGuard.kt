package au.com.shiftyjelly.pocketcasts.voicecontrol.service

/**
 * The wall-clock bounds in these tests are hang guards, not timing assertions: correctness is
 * asserted in simulated time, and all the real-thread work completes in milliseconds when the
 * host runs it. This constant is one generous ceiling so a genuinely wedged subject fails the
 * suite instead of hanging it, on a loaded host as well as a quiet one.
 */
internal const val WEDGE_GUARD_MS: Long = 600_000L
