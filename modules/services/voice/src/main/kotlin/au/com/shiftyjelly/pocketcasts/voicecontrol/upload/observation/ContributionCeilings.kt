package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation

/**
 * The compiled per-clip and per-metadata ceilings that bound ONE contribution record.
 *
 * These were previously carried on the server-issued allowance token, so a capture's bound was
 * whatever a provisioned batch selected. Core c74d7e30 removes the allowance entirely (spec
 * §"Actual upload usage"), and the contract keeps these bounds explicitly. the wake-only sharing rules then
 * lowered the audio bound to the wake-only sharing shape:
 *
 * > Bound each kept clip: at most 5 seconds from speech onset — 160,044 WAV bytes
 * > (16 kHz mono PCM16 plus the 44-byte header), with at most 65,536 metadata bytes. These ceilings
 * > are not a reservation or a daily charge.
 *
 * So the bound did not disappear with its former carrier — it became a compiled constant again,
 * independent of any server response and therefore of any server round trip. Keeping them here
 * rather than inline at the observer means the value is stated once and cannot drift between the
 * admission path and the encoder.
 *
 * The queue is bounded by the daily keep limit and the 7-day expiry, not by a cap here.
 */
object ContributionCeilings {

    /**
     * Maximum encoded-WAV bytes the pipeline RETAINS for one segment (prefix included): 60,000 ms
     * at 16 kHz mono PCM16, plus the 44-byte WAV header. This is the retention ceiling only; the
     * KEPT clip is bounded at publication — 5 seconds from speech onset (160,044 bytes, the
     * server's bound), with the pre-speech prefix dropped and over-length speech discarded,
     * never truncated (the wake-only sharing rules). Not a reservation — a bound on what may be retained.
     */
    const val MAX_CLIP_BYTES: Long = 1_920_044

    /** Maximum metadata-envelope bytes for one clip. */
    const val MAX_METADATA_BYTES: Int = 65_536
}
