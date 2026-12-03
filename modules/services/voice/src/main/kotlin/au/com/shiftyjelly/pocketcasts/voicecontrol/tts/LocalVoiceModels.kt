package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelFile
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec

/**
 * The local voice models (spec tts.md §Model and hosting).
 *
 * Files are mirrored unchanged on `https://download.auris.fm` under
 * `tts/supertonic-3-int8/<version>/`, discovered through `latest.json`, and
 * downloaded with the recognition pipeline's existing per-file downloader
 * ([au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager.ensureModel]).
 * Until the mirror is live, tests run against a local manifest fixture
 * serving the same layout; the base URL is one constant, so enabling the
 * mirror changes nothing else.
 */
object LocalVoiceModels {

    /** THE single place the mirror host is named. */
    const val MIRROR_BASE_URL: String = "https://download.auris.fm/tts/supertonic-3-int8"

    const val SUPER_TONIC_VERSION = "2026-05-11"

    const val SUPER_TONIC_RELEASE_NAME = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"

    /**
     * One fixed speaker ID for every language; the owner picks the voice
     * during the manual test and both apps use the same ID.
     */
    const val SPEAKER_ID = 0

    /**
     * The Chinese model slot is OPEN (guru has not chosen a commercially
     * licensed model yet). When it lands it becomes a second [ModelSpec] here
     * with its own release directory and Settings row; the mapping table in
     * [TtsVoiceMapping] already resolves its languages.
     */

    private val supertonicMemberHashes: Map<String, String> = mapOf(
        "duration_predictor.int8.onnx" to "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db",
        "text_encoder.int8.onnx" to "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff",
        "vector_estimator.int8.onnx" to "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd",
        "vocoder.int8.onnx" to "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152",
        "tts.json" to "42078d3aef1cd43ab43021f3c54f47d2d75ceb4e75f627f118890128b06a0d09",
        "unicode_indexer.bin" to "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30",
        "voice.bin" to "67d5209b0ee8ce6c74105ffbe12fe6a7628aea3b4ba2fcb308a4a67938a93ce8",
    )

    /** Files the resident engine needs, with pinned content hashes, under the mirror layout. */
    val supertonicSpec: ModelSpec = ModelSpec(
        files = supertonicMemberHashes.map { (filename, sha256) ->
            ModelFile(
                url = "$MIRROR_BASE_URL/$SUPER_TONIC_VERSION/$filename",
                filename = filename,
                sha256 = sha256,
                manifestId = SUPER_TONIC_RELEASE_NAME,
            )
        },
        targetDir = "tts-supertonic-3-int8",
    )
}
