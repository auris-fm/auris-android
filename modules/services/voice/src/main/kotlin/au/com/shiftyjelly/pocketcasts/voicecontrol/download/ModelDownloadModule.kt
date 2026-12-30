package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.VoiceLanguage
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

@Retention(AnnotationRetention.BINARY)
@Qualifier
annotation class VerifyReadyOnDisk

@Retention(AnnotationRetention.BINARY)
@Qualifier
annotation class MissingBytes

@Qualifier annotation class LanguageOverrideFn

@Retention(AnnotationRetention.BINARY)
@Qualifier
annotation class FreeSpaceBytes

@Retention(AnnotationRetention.BINARY)
@Qualifier
annotation class DownloadManagerState

@Retention(AnnotationRetention.BINARY)
@Qualifier
annotation class DownloadScope

/**
 * Wiring behind the first-launch download decision.
 *
 * - [VerifyReadyOnDisk] derives the controller's state from disk with the same verified
 *   checks the listening service used to run, so Ready survives process death.
 * - [MissingBytes] counts only the files still to be written (Onboarding: the free-space
 *   check covers the files still to write, so a mostly-downloaded set does not demand the
 *   full floor again). The ASR manifests carry no byte counts; while any ASR file is
 *   missing, the whole-set estimate is charged once, plus the router model's true missing
 *   bytes from its cached manifest.
 * - [FreeSpaceBytes] is the app-files volume's usable space.
 * - [DownloadManagerState] is the downloader's per-file progress flow, which moves the
 *   "Getting voice ready · N%" line.
 */
@Module
@InstallIn(SingletonComponent::class)
object ModelDownloadModule {

    @Provides
    @Singleton
    @VerifyReadyOnDisk
    fun provideVerifyReadyOnDisk(
        manager: ModelManager,
        selector: AsrBackendSelector,
        translationAvailability: TranslationModelAvailability,
        voiceLanguage: VoiceLanguage,
    ): DiskVerifier = DiskVerifier(
        modelsVerified = {
            val backend = selector.select()
            backend != null &&
                manager.isModelReadyVerified(backend.requiredModel) &&
                manager.isLfmModelReady()
        },
        sourceLanguage = { voiceLanguage.resolved() },
        translationAvailability = translationAvailability,
    )

    @Provides
    @Singleton
    @LanguageOverrideFn
    fun provideLanguageOverride(settings: au.com.shiftyjelly.pocketcasts.preferences.Settings): () -> String = {
        settings.voiceLanguageOverride.value
    }

    @Provides
    @Singleton
    @MissingBytes
    fun provideMissingBytes(
        manager: ModelManager,
        selector: AsrBackendSelector,
    ): MissingBytesFn = MissingBytesFn {
        val backend = selector.select()
        if (backend == null) {
            0L // unsupported language downloads nothing
        } else {
            // While the ASR set is incomplete its missing share is the set estimate minus
            // what has actually landed, so the overall percent moves as bytes arrive
            // (the notification would sit at 0% for the whole ASR download).
            val asr = if (manager.isModelReady(backend.requiredModel)) {
                0L
            } else {
                maxOf(0L, ModelDownloadController.ASR_SET_ESTIMATE_BYTES - manager.downloadedNonLfmBytes())
            }
            asr + manager.missingLfmBytes()
        }
    }

    @Provides
    @FreeSpaceBytes
    fun provideFreeSpaceBytes(@ApplicationContext context: Context): FreeSpaceFn = FreeSpaceFn {
        context.filesDir.usableSpace
    }

    @Provides
    @Singleton
    fun provideTranslationModelAvailability(
        translator: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.GoogleMlKitTranslator,
    ): TranslationModelAvailability = translator

    @Provides
    @Singleton
    fun provideVoiceLanguageSupport(selector: AsrBackendSelector): VoiceLanguageSupport = object : VoiceLanguageSupport {
        override fun isSupported(): Boolean = selector.select() != null
    }

    @Provides
    @Singleton
    @DownloadScope
    fun provideDownloadScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Provides
    fun provideJobScheduler(@ApplicationContext context: Context): JobScheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    @Provides
    fun provideServiceComponent(@ApplicationContext context: Context): ComponentName = ComponentName(context, ModelDownloadService::class.java)

    @Provides
    @DownloadManagerState
    fun provideDownloadManagerState(manager: ModelManager): ManagerStateFn = ManagerStateFn { manager.downloadProgressBytes }
}
