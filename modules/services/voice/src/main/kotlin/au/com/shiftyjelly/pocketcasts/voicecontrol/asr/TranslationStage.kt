package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import kotlinx.coroutines.Job

/**
 * Converts a native-language transcript to English when the source language is not
 * English and the ASR backend did not already translate.
 *
 * The sole implementation is Google ML Kit (on-device translation).
 */
interface TranslationStage {
    /**
     * Whether the model for [sourceLanguage] is already on the device.
     *
     * Answers without suspending or downloading: recognition must never wait on a model
     * download. See [startDownload] for the case where it answers `false`.
     */
    fun isReady(sourceLanguage: String): Boolean

    /**
     * Begin downloading the model for [sourceLanguage] without waiting for it to finish.
     *
     * Called instead of blocking when [isReady] answers `false`, so the next utterance can
     * use the model. Must not suspend the caller and must be safe to call repeatedly: at
     * most one download per language is in flight. The returned job is that in-flight
     * download (the existing one when a download is already running); recognition ignores it,
     * and only onboarding's first-launch job awaits it, because there Ready means installed.
     */
    fun startDownload(sourceLanguage: String): Job

    /**
     * Suspends until the readiness answer behind [isReady] has been loaded. A caller that must not
     * get the conservative pre-load answer (onboarding's first-launch job) waits here first.
     */
    suspend fun awaitInitialLoad()

    /** Translate UTF-8 text from [sourceLanguage] to English. */
    suspend fun translate(text: String, sourceLanguage: String): Result<String>
}
