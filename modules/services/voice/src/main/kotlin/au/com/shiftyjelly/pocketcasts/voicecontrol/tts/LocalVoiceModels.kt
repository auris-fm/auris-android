package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelFile
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec

/**
 * The local voice models (spec tts.md §Model and hosting).
 *
 * Until the mirror on `download.auris.fm` exists, the Supertonic files are
 * read from the upstream sherpa-onnx release behind ONE config constant
 * ([UPSTREAM_TTS_RELEASE_BASE_URL]); the mirror swap later changes only that
 * constant.
 */
object LocalVoiceModels {

    /** THE single place the upstream host is named (spec: one config constant). */
    const val UPSTREAM_TTS_RELEASE_BASE_URL: String =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"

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

    /**
     * The upstream release ships one archive; member files and their content
     * hashes are pinned here and verified after extraction.
     */
    const val ARCHIVE_URL = "$UPSTREAM_TTS_RELEASE_BASE_URL/$SUPER_TONIC_RELEASE_NAME.tar.bz2"
    const val ARCHIVE_SHA256 = "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427"
    const val ARCHIVE_MEMBER_PREFIX = "$SUPER_TONIC_RELEASE_NAME/"

    val supertonicMemberHashes: Map<String, String> = mapOf(
        "duration_predictor.int8.onnx" to "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db",
        "text_encoder.int8.onnx" to "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff",
        "vector_estimator.int8.onnx" to "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd",
        "vocoder.int8.onnx" to "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152",
        "tts.json" to "42078d3aef1cd43ab43021f3c54f47d2d75ceb4e75f627f118890128b06a0d09",
        "unicode_indexer.bin" to "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30",
        "voice.bin" to "67d5209b0ee8ce6c74105ffbe12fe6a7628aea3b4ba2fcb308a4a67938a93ce8",
    )

    /** Member files the resident engine needs, with pinned content hashes. */
    val supertonicSpec: ModelSpec = ModelSpec(
        files = supertonicMemberHashes.map { (filename, sha256) ->
            ModelFile(
                url = ARCHIVE_URL,
                filename = filename,
                sha256 = sha256,
                manifestId = SUPER_TONIC_RELEASE_NAME,
            )
        },
        targetDir = "tts-supertonic-3-int8",
    )
}
