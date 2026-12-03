package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.ModelsReadyCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber

/** What the routing layer needs from the resident-model owner (a seam for tests). */
interface LocalModelOwner {
    fun loadedEngine(): SupersessionAwareLocalTts?
    val currentState: TtsModelState
    suspend fun ensureLoaded(force: Boolean = false): SupersessionAwareLocalTts?
    fun release()
    suspend fun delete()
}

/**
 * Picks one engine per `speak()` call (spec tts.md §Architecture):
 *
 * - [LocalVoiceTtsEngine] (sherpa-onnx `OfflineTts`) when the language maps to
 *   a local model and that model is loaded.
 * - The system engine (the platform voice, unchanged from today) otherwise:
 *   other languages, model not yet downloaded, not loaded, released under
 *   memory pressure, or failed.
 *
 * Callers never choose an engine. A local failure for one utterance falls back
 * Callers never choose an engine. A local failure for one utterance falls back
 * to the system voice for THAT utterance (spec §Error Handling); a superseded
 * local job never falls back — the newer utterance is already speaking.
 *
 * The controller is the SINGLETON injected here — production loads its first
 * model through this very object (`triggerLoad` calls `ensureLoaded`), never
 * through a separate instance, so bootstrap cannot dead-end.
 */
class RoutingTtsEngine(
    private val systemEngine: TtsEngine,
    private val modelController: LocalModelOwner,
    private val modelsReady: ModelsReadyCondition,
    private val scope: CoroutineScope,
) : TtsEngine {

    /** Reason already logged for the current load attempt (log once per attempt, spec). */
    @Volatile private var lastLoggedFailure: String? = null

    /** Language whose load was last requested, to coalesce duplicate triggers. */
    @Volatile private var loadRequestedFor: String? = null

    /**
     * Warm-up (spec §Provider behavior): warm the system engine at ModelsReady
     * and start the local-model load for the response language. Safe to call
     * repeatedly (download verifies → load coalesced).
     */
    override suspend fun warmUp(language: String) {
        systemEngine.warmUp(language)
        if (modelsReady.state.value !is VoiceControlRuleState.Allowed) return
        if (TtsVoiceMapping.resolveLocalModel(language) == null) return
        triggerLoad(language)
    }

    private fun triggerLoad(language: String) {
        val family = TtsVoiceMapping.resolveLocalModel(language) ?: return
        loadRequestedFor = family
        scope.launch {
            val engine = modelController.ensureLoaded() ?: return@launch
            // Spec: after a load, prefill the fixed confirmation lines in the
            // background so the common lines start at once.
            engine.prefill(LocalVoiceTtsEngine.PREFILL_PHRASES, language)
        }
    }

    /** Local engine when the model is loaded and covers [language]; null → system voice. */
    private fun localEngineFor(language: String): SupersessionAwareLocalTts? {
        val family = TtsVoiceMapping.resolveLocalModel(language) ?: return null
        val engine = modelController.loadedEngine() ?: run {
            // Not loaded: start the load (covers "download verified after
            // ModelsReady" and "speak in another model's language swaps"), but
            // this utterance uses the system voice.
            if (modelsReady.state.value is VoiceControlRuleState.Allowed) {
                triggerLoad(language)
            }
            return null
        }
        // The only resident model covers the Supertonic languages; the Chinese
        // slot is open and resolves to no engine until a model lands.
        return if (family in TtsVoiceMapping.SUPERTONIC_LANGUAGES) engine else null
    }

    override suspend fun speak(text: String, language: String): Boolean {
        // CROSS-ENGINE SUPERSESSION: a newer utterance replaces any in-flight
        // local one EVEN WHEN this one routes to the system voice — the old
        // local audio must not keep speaking under or after the replacement.
        modelController.loadedEngine()?.interrupt()
        val local = localEngineFor(language)
        if (local != null) {
            try {
                val outcome = local.speakOrSuperseded(text, language)
                return when (outcome) {
                    LocalSpeakOutcome.PLAYED -> true

                    // A superseded job's audio is discarded and never falls back
                    // to the system voice (spec §Generation and interruption):
                    // the newer utterance is already speaking.
                    LocalSpeakOutcome.SUPERSEDED -> false

                    // The engine was released under this utterance (e.g. a
                    // memory warning mid-answer): local failure, fall back.
                    LocalSpeakOutcome.RELEASED -> {
                        logFallbackOnce("local engine released mid-utterance")
                        return systemEngine.speak(text, language)
                    }

                    LocalSpeakOutcome.FAILED -> {
                        logFallbackOnce("local generation failed or returned empty audio")
                        return systemEngine.speak(text, language)
                    }
                }
            } catch (e: TtsPlaybackIncompleteException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                // A cancelled local utterance propagates; it never becomes a
                // system-voice fallback.
                throw e
            } catch (e: Exception) {
                logFallbackOnce("local engine error: ${e.message}")
                return systemEngine.speak(text, language)
            }
        }
        return systemEngine.speak(text, language)
    }

    private fun logFallbackOnce(reason: String) {
        if (lastLoggedFailure != reason) {
            lastLoggedFailure = reason
            Timber.w("Local voice unavailable for this utterance: %s", reason)
        }
    }

    /** Release both engines (voice-control stop). */
    override fun release() {
        modelController.release()
        systemEngine.release()
    }

    /**
     * Memory pressure (Android `onTrimMemory` at TRIM_MEMORY_RUNNING_LOW or
     * above): release the resident model; the system voice speaks until the
     * next load.
     */
    fun onMemoryPressure() {
        modelController.release()
    }

    /**
     * Settings delete (spec §Load, release and cache): releases the model if
     * resident, drops its cache entries, removes the verified files; only its
     * languages return to the system voice.
     */
    suspend fun deleteLocalModel() {
        loadRequestedFor = null
        modelController.delete()
    }
}
