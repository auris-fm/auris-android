package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.Manifest
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dagger.Module
import dagger.Provides
import javax.inject.Qualifier
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Singleton

/**
 * Real probes behind the first-launch download decision. Kept deliberately thin: the
 * microphone prompt and the voice Settings toggle are wired in the onboarding PRs that
 * own them; until then the probes answer the safe defaults (never prompt, treat voice
 * as enabled) which the tests already prove the download does not depend on.
 */
@Retention(AnnotationRetention.BINARY)
@Qualifier annotation class TotalDownloadBytes

@Retention(AnnotationRetention.BINARY)
@Qualifier annotation class FreeSpaceBytes

@Module
@InstallIn(SingletonComponent::class)
object ModelDownloadModule {

    /** Conservative floor for the whole model set (ASR models + LFM router + headroom);
     *  the ASR manifests carry no byte counts, so the floor stays until sizes are
     *  published. The controller seam takes any provider. */
    const val MINIMUM_FREE_BYTES: Long = 750L * 1000 * 1000

    @Provides
    fun provideMicPermissionProbe(@ApplicationContext context: Context): MicPermissionProbe =
        object : MicPermissionProbe {
            override val isGranted: Boolean
                get() = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            // Requesting is the onboarding flow's job (step 3) or Settings' — never the
            // download's. Deliberately a no-op here.
            override fun request() = Unit
        }

    @Provides
    @Singleton
    fun provideVoiceEnabledProbe(): VoiceEnabledProbe = object : VoiceEnabledProbe {
        // The Settings toggle (PR: microphone prompt gating) supplies this; until then
        // the download behaves as if voice is enabled, which it must not depend on.
        private val enabled = AtomicBoolean(true)
        override val isEnabled: Boolean get() = enabled.get()
    }

    @Provides
    @Singleton
    fun provideVoiceLanguageSupport(selector: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector): VoiceLanguageSupport =
        object : VoiceLanguageSupport {
            override fun isSupported(): Boolean = selector.select() != null
        }

    @Provides
    fun provideJobScheduler(@ApplicationContext context: Context): JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    @Provides
    fun provideServiceComponent(@ApplicationContext context: Context): ComponentName =
        ComponentName(context, ModelDownloadService::class.java)

    @Provides @TotalDownloadBytes
    fun provideTotalDownloadBytes(): () -> Long = { MINIMUM_FREE_BYTES }

    @Provides @FreeSpaceBytes
    fun provideFreeSpaceBytes(@ApplicationContext context: Context): () -> Long = {
        context.filesDir.usableSpace
    }
}
