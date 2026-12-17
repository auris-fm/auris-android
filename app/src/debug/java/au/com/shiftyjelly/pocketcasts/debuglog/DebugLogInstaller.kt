package au.com.shiftyjelly.pocketcasts.debuglog

import android.app.Application
import android.content.Context
import android.os.Bundle
import au.com.shiftyjelly.pocketcasts.BuildConfig
import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceTurnRequestId
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.UUID
import kotlinx.coroutines.runBlocking
import timber.log.Timber

/**
 * Wires the staging sink into the debug build (docs/specs/debug-log-upload.md): plants the
 * tree, starts the sender, and flushes when the app moves to the background. Called from
 * `PocketCastsApplication.setupLogging` by reflection, so the class — and with it the route
 * path — is compiled into the debug source set only and the release artifact cannot carry it.
 */
object DebugLogInstaller {

    @dagger.hilt.EntryPoint
    @InstallIn(SingletonComponent::class)
    interface DebugLogEntryPoint {
        fun aurisToken(): AurisScopedTokenProviding
    }

    fun install(app: Application) {
        // Only a build pointed at the staging cloud installs the uploader: debugProd and
        // prototype keep the blank default and carry no upload loop.
        if (BuildConfig.AURIS_GATEWAY_URL.isBlank()) return
        val queue = DebugLogQueue()
        val token = EntryPointAccessors.fromApplication(app, DebugLogEntryPoint::class.java).aurisToken()

        Timber.plant(
            DebugLogSink(
                queue = queue,
                clock = System::currentTimeMillis,
                requestId = { VoiceTurnRequestId.current },
            ),
        )

        val prefs = app.getSharedPreferences("debug_log_upload", Context.MODE_PRIVATE)
        val installId = prefs.getString("install_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("install_id", it).apply()
        }

        val uploader = DebugLogUploader(
            queue = queue,
            transport = HttpDebugLogTransport(BuildConfig.AURIS_GATEWAY_URL),
            batchFields = {
                DebugLogBatchFields(
                    installId = installId,
                    platform = "android",
                    appVersion = BuildConfig.VERSION_NAME,
                    build = BuildConfig.VERSION_CODE.toString(),
                    commit = BuildConfig.AURIS_COMMIT,
                    dropped = 0,
                )
            },
            currentToken = { runBlocking { token.currentToken() } },
            refreshToken = { runBlocking { token.refreshToken(); token.currentToken() } },
        )

        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: android.app.Activity) {
                if (started++ == 0) {
                    // Foreground again; any pending background flush is moot.
                }
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                if (--started == 0) {
                    uploader.requestFlush()
                }
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })

        Thread(uploader, "debug-log-upload").apply {
            isDaemon = true
            start()
        }
    }
}
