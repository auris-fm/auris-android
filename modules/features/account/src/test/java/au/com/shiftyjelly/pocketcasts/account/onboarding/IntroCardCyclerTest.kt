package au.com.shiftyjelly.pocketcasts.account.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The step-2 card cycles through the Ask/Jump/Find items on its own every few
 * seconds and loops; tapping a tab shows that item and stops the cycling.
 */
class IntroCardCyclerTest {

    private val items = listOf("Ask", "Jump", "Find")

    @Test
    fun `starts on the first item`() {
        assertEquals(0, IntroCardCycler(items).currentIndex)
    }

    @Test
    fun `tick advances and loops`() {
        val cycler = IntroCardCycler(items)
        cycler.tick()
        assertSame("Jump", cycler.current)
        cycler.tick()
        assertSame("Find", cycler.current)
        cycler.tick()
        assertSame("Ask", cycler.current)
    }

    @Test
    fun `selecting a tab shows that item and stops the cycling`() {
        val cycler = IntroCardCycler(items)
        cycler.select(2)
        assertSame("Find", cycler.current)
        cycler.tick()
        assertEquals(2, cycler.currentIndex)
        cycler.tick()
        assertEquals(2, cycler.currentIndex)
    }
}
