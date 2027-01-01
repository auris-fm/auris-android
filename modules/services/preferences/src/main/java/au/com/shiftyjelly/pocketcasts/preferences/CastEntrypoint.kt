package au.com.shiftyjelly.pocketcasts.preferences

import androidx.annotation.VisibleForTesting

/**
 * The single switch for Cast's user-facing entry points.
 *
 * Cast stays hidden for release: the entrypoints are removed while the Cast code is kept for
 * when it comes back (PR 289). Every UI surface that would build `CastContext` on main — the
 * toolbar button, the playlist page buttons, the podcast page and player-shelf cast buttons,
 * the shelf's Cast item — checks this before it touches Cast, and CastManagerImpl skips its
 * background GMS load while it is off. It lives in preferences because every module that shows
 * a Cast surface already depends on it.
 */
object CastEntrypoint {
    @VisibleForTesting
    @set:VisibleForTesting
    var enabled: Boolean = false
        private set

    @VisibleForTesting
    fun setEnabledForTesting(enabled: Boolean) {
        this.enabled = enabled
    }
}
