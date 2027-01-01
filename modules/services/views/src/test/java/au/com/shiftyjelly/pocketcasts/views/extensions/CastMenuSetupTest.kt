package au.com.shiftyjelly.pocketcasts.views.extensions

import android.view.Menu
import android.view.MenuItem
import androidx.appcompat.view.menu.MenuBuilder
import androidx.core.view.children
import androidx.mediarouter.app.MediaRouteActionProvider
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.preferences.CastEntrypoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * With the Cast entrypoints off, setupChromeCastButton must hide the inflated media route menu
 * item rather than leave an empty action slot or a "Play on" overflow entry behind.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CastMenuSetupTest {

    private fun menuWithCastItem(): Pair<Menu, MenuItem> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val menu = MenuBuilder(context)
        val item = menu.add(Menu.NONE, Menu.NONE, 0, "media_route_menu_item").also {
            // The real menus attach a MediaRouteActionProvider; its button is only built when
            // the item view is created, which keeps GMS views out of this test.
            androidx.core.view.MenuItemCompat.setActionProvider(it, MediaRouteActionProvider(context))
            it.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        return menu to item
    }

    @Test
    fun `the cast item is hidden while the entrypoints are off`() {
        assertEquals(false, CastEntrypoint.ENABLED)
        val (menu, item) = menuWithCastItem()

        menu.setupChromeCastButton(context = context(), onClick = {})

        assertFalse("the cast menu item is still visible", item.isVisible)
    }

    @Test
    fun `no visible item is left with a MediaRouteButton action view`() {
        val (menu, item) = menuWithCastItem()

        menu.setupChromeCastButton(context = context(), onClick = {})

        val visible = menu.children.filter { it.isVisible }
        assertNotNull(visible)
        assertFalse("a visible cast item remains", visible.contains(item))
    }

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext
}
