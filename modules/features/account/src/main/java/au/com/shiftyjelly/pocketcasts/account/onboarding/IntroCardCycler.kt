package au.com.shiftyjelly.pocketcasts.account.onboarding

/**
 * Drives the step-2 conversation card over its items. The card moves to the
 * next item on its own every few seconds and loops; tapping a tab shows that
 * item and stops the cycling for the rest of the screen. The screen calls
 * [tick] from a timer.
 */
class IntroCardCycler<T>(private val items: List<T>) {

    init {
        require(items.isNotEmpty()) { "The cycler needs at least one item" }
    }

    var currentIndex: Int = 0
        private set

    val current: T get() = items[currentIndex]

    private var cycling = true

    /** Advances to the next item, looping back to the first. No-op after a select. */
    fun tick() {
        if (!cycling) return
        currentIndex = (currentIndex + 1) % items.size
    }

    /** Shows the item at [index] and stops the cycling. */
    fun select(index: Int) {
        currentIndex = index.coerceIn(0, items.size - 1)
        cycling = false
    }
}
