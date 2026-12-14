package au.com.shiftyjelly.pocketcasts.preferences.voice

/**
 * The intro offer's "choose one of the 8 supported languages" action (a phone
 * whose own language has no voice support). The voice module's implementation
 * persists the choice so the chosen language's models are the ones selected
 * from then on, and starts that language's download once.
 */
interface VoiceLanguageChooser {
    fun choose(language: String)
}
