package au.com.shiftyjelly.pocketcasts.debuglog

import android.app.Application
import android.content.Context
import androidx.startup.Initializer

/**
 * App Startup entry point, wired by `app/src/debug/AndroidManifest.xml` into the
 * InitializationProvider that main already declares. The debug variant merges the meta-data,
 * so the sink is planted at process start with a compiler-visible dependency — no
 * reflection, and the release variant has neither the class nor the meta-data. Runs before
 * `Application.onCreate`, which satisfies "on from launch".
 */
class DebugLogStartupInitializer : Initializer<Unit> {

    override fun create(context: Context) {
        DebugLogInstaller.install(context.applicationContext as Application)
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
