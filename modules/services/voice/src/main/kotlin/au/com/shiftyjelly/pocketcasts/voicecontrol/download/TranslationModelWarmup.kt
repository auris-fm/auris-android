package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage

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

    /**
     * STARTS the download and returns: the model installs beside recognition, so a slow ML Kit
     * download can never hold the first-launch job's Ready gate open. An already-installed model
     * starts nothing, and a language outside the warm set is a no-op.
     */
    suspend fun warm(stage: TranslationStage, sourceLanguage: String): Result<Unit> {
        if (sourceLanguage.lowercase() !in warmLanguages) {
            return Result.success(Unit) // no translation model for this language
        }
        if (!stage.isReady(sourceLanguage)) stage.startDownload(sourceLanguage)
        return Result.success(Unit)
    }
}
