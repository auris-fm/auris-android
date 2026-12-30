package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.VoiceLanguage

/**
 * Onboarding: "Translation model (zh/ja/ko/yue phones). Where the platform downloads it
 * quietly, it starts with the other models." ML Kit downloads quietly, so the first-launch
 * job starts it after the ASR and router models, before the verification gate. Recognition is
 * not blocked on it: an unready model simply translates nothing until it installs.
 */
object TranslationModelWarmup {

    /** Languages the first-launch warmup covers (the product translation set). */
    // de/es/fr translate natively inside the Canary backend; only zh/ja/ko/yue use ML Kit.
    val warmLanguages = setOf("zh", "yue", "ja", "ko")

    /** Warms the model for the language voice runs in: the chosen one, or the phone's locale. */
    suspend fun warm(stage: TranslationStage, voiceLanguage: VoiceLanguage): Result<Unit> = warm(stage, sourceLanguage = voiceLanguage.resolved())

    /**
     * Awaits the model install: on the first-launch job Ready means INSTALLED (the recognition-pipeline spec's
     * never-wait rule covers recognition only, which ignores the returned download). An
     * already-installed model starts nothing and returns at once, and a language outside the
     * warm set is a no-op.
     */
    suspend fun warm(stage: TranslationStage, sourceLanguage: String): Result<Unit> {
        if (sourceLanguage.lowercase() !in warmLanguages) {
            return Result.success(Unit) // no translation model for this language
        }
        // Wait for the readiness cache before asking: before it loads, an installed model reads
        // as missing, which would start a pointless download and report failure.
        stage.awaitInitialLoad()
        if (stage.isReady(sourceLanguage)) return Result.success(Unit)
        stage.startDownload(sourceLanguage).join()
        // The download reports its own failure only through the cache it leaves untouched, so
        // the gate reads the same answer recognition would.
        return if (stage.isReady(sourceLanguage)) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("translation model for $sourceLanguage is not installed"))
        }
    }
}
