package au.com.shiftyjelly.pocketcasts.views.extensions

import android.view.Menu
import android.view.MenuItem
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.widget.Toolbar
import androidx.core.view.children
import androidx.mediarouter.app.MediaRouteActionProvider
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.preferences.CastEntrypoint
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.model.ThemeSetting
import au.com.shiftyjelly.pocketcasts.repositories.chromecast.CastManager
import au.com.shiftyjelly.pocketcasts.repositories.chromecast.ChromeCastAnalytics
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import au.com.shiftyjelly.pocketcasts.views.fragments.BaseFragmentToolbar.ChromeCastButton
import au.com.shiftyjelly.pocketcasts.views.helper.NavigationIcon
import au.com.shiftyjelly.pocketcasts.views.helper.ToolbarColors
import com.automattic.eventhorizon.EventHorizon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * With the Cast entrypoints off, setupChromeCastButton must hide the inflated media route menu
 * item rather than leave an empty action slot or a "Play on" overflow entry behind.
 */
@RunWith(RobolectricTestRunner::class)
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

    /**
     * A real analytics object over fake collaborators: ChromeCastAnalytics is final, so it can't
     * be mocked. With the entrypoints off nothing in it runs.
     */
    private fun fakeAnalytics(): ChromeCastAnalytics {
        val scope = CoroutineScope(SupervisorJob())
        return ChromeCastAnalytics(
            eventHorizon = mock<EventHorizon>(),
            castManager = mock<CastManager>(),
            applicationScope = scope,
        )
    }

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext.also {
        // MediaRouteButton measures contrast against the theme's background at construction;
        // the app's style under Robolectric leaves it translucent, so pin an appcompat theme.
        it.setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light)
    }

    @Test
    fun `Toolbar setup with the cast button shown hides the item while the entrypoints are off`() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light)
        controller.setup()
        val toolbar = Toolbar(activity)
        val providerItem = toolbar.menu.add(Menu.NONE, Menu.NONE, 0, "media_route_menu_item").also {
            androidx.core.view.MenuItemCompat.setActionProvider(it, MediaRouteActionProvider(activity))
            it.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }

        val settings = mock<Settings>()
        whenever(settings.theme).thenReturn(
            UserSetting.Mock(
                initialValue = ThemeSetting.LIGHT,
                sharedPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity),
            ),
        )

        toolbar.setup(
            chromeCastButton = ChromeCastButton.Shown(fakeAnalytics()),
            navigationIcon = NavigationIcon.None,
            activity = activity,
            theme = Theme(settings),
            toolbarColors = ToolbarColors(iconColor = 0, titleColor = 0, backgroundColor = 0),
        )

        assertFalse("the cast menu item survives Toolbar.setup with the entrypoints off", providerItem.isVisible)
    }
}
