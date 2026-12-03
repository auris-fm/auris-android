package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

/**
 * The local voice models (spec tts.md §Model and hosting).
 *
 * The release is discovered through `tts/supertonic-3-int8/latest.json` and
 * downloaded per the manifest it carries (spec tts.md §Hosting) — see
 * [au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager.downloadLocalVoiceModelInto].
 * Nothing about the release (files, hashes, sizes) is pinned in the app.
 */
object LocalVoiceModels {

    const val SUPER_TONIC_RELEASE_NAME = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"

    /**
     * One fixed speaker ID for every language; the owner picks the voice
     * during the manual test and both apps use the same ID.
     */
    const val SPEAKER_ID = 0

    /**
     * The Chinese model slot is OPEN (guru has not chosen a commercially
     * licensed model yet). When it lands it gets its own `latest.json`
     * discovery document and Settings row; the mapping table in
     * [TtsVoiceMapping] already resolves its languages.
     */
}
