package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage

/**
 * Onboarding: "Translation model (zh/ja/ko/yue phones). Where the platform downloads it
 * quietly, it starts with the other models." ML Kit downloads quietly, so the first-launch
 * job warms it after the ASR and router models and BEFORE the verification gate — a failing
 * translation download must leave Ready unreported (voice stays blocked until it installs).
 */
object TranslationModelWarmup {

    /** Languages the first-launch warmup covers (the product translation set). */
    // de/es/fr translate natively inside the Canary backend; only zh/ja/ko/yue use ML Kit.
    private val WARM_LANGUAGES = setOf("zh", "yue", "ja", "ko")

    suspend fun warm(stage: TranslationStage, sourceLanguage: String): Result<Unit> {
        if (sourceLanguage.lowercase() !in WARM_LANGUAGES) {
            return Result.success(Unit) // no translation model for this language
        }
        return stage.ensureReady(sourceLanguage)
    }
}
