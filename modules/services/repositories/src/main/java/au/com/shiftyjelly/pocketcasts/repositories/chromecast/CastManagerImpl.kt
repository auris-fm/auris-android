package au.com.shiftyjelly.pocketcasts.repositories.chromecast

import android.content.Context
import androidx.core.content.ContextCompat
import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.preferences.CastEntrypoint
import au.com.shiftyjelly.pocketcasts.repositories.di.DefaultDispatcher
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.eventhorizon.ChromecastStartedCastingEvent
import com.automattic.eventhorizon.ChromecastStoppedCastingEvent
import com.automattic.eventhorizon.EventHorizon
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.Session
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class CastManagerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val eventHorizon: EventHorizon,
    private val castContextLoader: CastContextLoader,
    @DefaultDispatcher private val initDispatcher: CoroutineDispatcher,
    @ApplicationScope scope: CoroutineScope,
) : CastManager {

    private val sessionManagerListener = CastSessionManagerListener()
    private var sessionListener: CastManager.SessionListener? = null

    private val _isConnectedFlow = MutableStateFlow(false)
    override val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()

    init {
        // CastContext.getSharedInstance binds to Google Play services and can block the calling
        // thread for seconds on a cold or slow device — the ANR trace of a cold start shows the
        // main thread waiting inside it while Application.onCreate built the graph. The load runs
        // on the injected dispatcher and delivers on a background executor; only the listener that
        // touches GMS's session manager goes back to the main executor.
        if (CastEntrypoint.enabled) {
            scope.launch(initDispatcher) {
                try {
                    val backgroundExecutor: Executor = initDispatcher.asExecutor()
                    val mainExecutor = ContextCompat.getMainExecutor(context)
                    castContextLoader.load(context, backgroundExecutor)
                        .addOnSuccessListener(mainExecutor) { castContext ->
                            castContext?.sessionManager?.addSessionManagerListener(sessionManagerListener)
                        }
                        .addOnFailureListener(mainExecutor) { e ->
                            LogBuffer.e(LogBuffer.TAG_PLAYBACK, "Failed to init CastContext shared instance ${e.message}")
                        }
                } catch (e: Exception) {
                    Timber.e(e, "Failed to setup Chromecast.")
                }
            }
        }
    }

    override suspend fun isAvailable(): Boolean {
        return withContext(Dispatchers.Main) {
            castAvailable()
        }
    }

    private fun castAvailable(): Boolean {
        return try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        } catch (e: Throwable) {
            Timber.e(e)
            false
        }
    }

    override suspend fun isConnected(): Boolean {
        return withContext(Dispatchers.Main) {
            try {
                getSessionManager()?.currentCastSession?.isConnected ?: false
            } catch (e: Throwable) {
                Timber.e(e)
                false
            }
        }
    }

    override suspend fun endSession() {
        withContext(Dispatchers.Main) {
            try {
                getSessionManager()?.endCurrentSession(true)
            } catch (e: Throwable) {
                Timber.e(e)
            }
        }
    }

    override suspend fun startSessionListener(sessionListener: CastManager.SessionListener) {
        withContext(Dispatchers.Main) {
            try {
                this@CastManagerImpl.sessionListener = sessionListener
            } catch (e: Throwable) {
                Timber.e(e)
            }
        }
    }

    override suspend fun stopSessionListener() {
        withContext(Dispatchers.Main) {
            sessionListener = null
        }
    }

    override suspend fun isPlaying(): Boolean = withContext(Dispatchers.Main) {
        return@withContext getSessionManager()?.currentCastSession?.remoteMediaClient?.isPlaying == true
    }

    private fun getSessionManager(): SessionManager? {
        if (!castAvailable()) return null
        return try {
            CastContext.getSharedInstance()?.sessionManager
        } catch (e: Exception) {
            LogBuffer.e(LogBuffer.TAG_PLAYBACK, "Couldn't load cast despite it reporting it is available")
            null
        }
    }

    private inner class CastSessionManagerListener : SessionManagerListener<Session> {

        override fun onSessionStarting(session: Session) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session starting")
        }

        override fun onSessionStarted(session: Session, s: String) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session started")
            eventHorizon.track(ChromecastStartedCastingEvent)
            sessionListener?.sessionStarted()
            _isConnectedFlow.value = true
        }

        override fun onSessionStartFailed(session: Session, i: Int) {
            LogBuffer.e(LogBuffer.TAG_PLAYBACK, "Cast session start failed with error code $i")
            sessionListener?.sessionFailed(i, CastManager.SessionFailureType.START)
            _isConnectedFlow.value = getSessionManager()?.currentCastSession?.isConnected == true
        }

        override fun onSessionEnding(session: Session) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session ending")
        }

        override fun onSessionEnded(session: Session, i: Int) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session ended with error code $i")
            eventHorizon.track(ChromecastStoppedCastingEvent)
            sessionListener?.sessionEnded()
            _isConnectedFlow.value = false
        }

        override fun onSessionResuming(session: Session, s: String) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session resuming")
        }

        override fun onSessionResumed(session: Session, b: Boolean) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session resumed, was suspended: $b")
            sessionListener?.sessionReconnected()
            _isConnectedFlow.value = true
        }

        override fun onSessionResumeFailed(session: Session, i: Int) {
            LogBuffer.e(LogBuffer.TAG_PLAYBACK, "Cast session resume failed with error code $i")
            sessionListener?.sessionFailed(i, CastManager.SessionFailureType.RESUME)
            _isConnectedFlow.value = getSessionManager()?.currentCastSession?.isConnected == true
        }

        override fun onSessionSuspended(session: Session, i: Int) {
            LogBuffer.i(LogBuffer.TAG_PLAYBACK, "Cast session suspended with reason $i")
            _isConnectedFlow.value = false
        }
    }
}
