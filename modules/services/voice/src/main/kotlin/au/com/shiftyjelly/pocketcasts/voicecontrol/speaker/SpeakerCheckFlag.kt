package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.BuildConfig

/**
 * The same-speaker check during the follow-up window (recognition-pipeline.md,
 * "Same-speaker check during grace"). OFF in release builds until a threshold is
 * pinned from the recording set and the legal review lands — debug builds exercise
 * the check's rules; nothing in a shipped app changes.
 *
 * The boundary is a build property, not a runtime flag a caller could flip, exactly
 * like the VAD diagnostics boundary in [au.com.shiftyjelly.pocketcasts.voicecontrol.audio.MicrophoneCapture].
 */
object SpeakerCheckFlag {
    /** True in debug builds only: the DI graph supplies a [SpeakerCheckController] then. */
    val enabled: Boolean get() = BuildConfig.DEBUG
}
