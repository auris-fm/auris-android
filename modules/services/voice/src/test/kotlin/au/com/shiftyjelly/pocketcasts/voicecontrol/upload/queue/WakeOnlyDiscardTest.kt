package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CaptureContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CollectionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ExecutionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.IssuedAuthority
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SealedCapture
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObservation
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Sharing keeps only short wake-word commands, discarded on the phone before anything is
 * written (the wake-only sharing rules). Each test pins one discard rule, the daily limit, and the fact that a
 * kept recording still holds only audio from speech onset.
 */
class WakeOnlyDiscardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val counters = FakeDailyKeptCounters()

    private fun publisher(queue: FolderQueue) = RecordingPublisher(
        queue = queue,
        appVersion = { "8.20" },
        appBuild = { "9452" },
        keptCounters = counters,
    )

    private fun sealed(
        wakeState: SegmentObservation.WakeState = SegmentObservation.WakeState.Detected,
        measurement: SegmentObservation.WakeMeasurement? = SegmentObservation.WakeMeasurement(0.91, 0.55),
        wakeRequired: Boolean = true,
        stageHistory: List<CollectionOutcome> = emptyList(),
        outcome: CollectionOutcome? = CollectionOutcome.Recognized(UUID.randomUUID(), "skip this ad", "en-US"),
        pcm: ShortArray = ShortArray(1_600) { 7 },
        speechOnsetSample: Int = 0,
        executionOutcome: ExecutionOutcome? = null,
    ): SealedCapture {
        val id = outcome?.captureId ?: UUID.randomUUID()
        return SealedCapture(
            captureId = id,
            context = CaptureContext(
                captureId = id,
                captureSession = 3,
                routeClass = "ordinary",
                // The fixture input is positively identified as headphones (the Voice Sharing spec).
                routeShareable = true,
                wakeRequired = wakeRequired,
                issuedAuthority = IssuedAuthority("a@b.c", "epoch-1", "voice-sharing-v2"),
            ),
            pcm = pcm,
            sampleRateHz = 16_000,
            wakeState = wakeState,
            wakeMeasurement = measurement,
            outcome = outcome,
            stageHistory = stageHistory,
            translation = null,
            asrInvocationModel = ModelRef.Named("whisper", "base"),
            routerInvocationModel = null,
            executionOutcome = executionOutcome,
            allowanceMetadataCap = null,
            speechOnsetSample = speechOnsetSample,
            cause = SealedCapture.CAUSE_TERMINAL,
        )
    }

    @Test
    fun `a wake-rejected segment is never written`() {
        val id = UUID.randomUUID()
        val refused = CollectionOutcome.NotCollected(id, "rejected_by_wake")
        val q = FolderQueue(tmp.newFolder("q"))
        assertFalse(publisher(q).publish(sealed(wakeState = SegmentObservation.WakeState.NotDetected, measurement = SegmentObservation.WakeMeasurement(0.05, 0.81), outcome = refused, stageHistory = listOf(refused))))
        assertEquals(0, q.count())
    }

    @Test
    fun `a capture whose wake was never measured is not kept`() {
        val q = FolderQueue(tmp.newFolder("q"))
        // Fail-closed: without a detector answer there is no `detected` decision to keep it on.
        assertFalse(publisher(q).publish(sealed(wakeState = SegmentObservation.WakeState.DetectorFailed, measurement = null)))
        assertEquals(0, q.count())
    }

    @Test
    fun `a grace follow-up is not kept even though speech exists`() {
        val q = FolderQueue(tmp.newFolder("q"))
        // A follow-up inside the grace window had no wake detection of its own, so nothing
        // addresses it to Auris and it is discarded like any wake-negative segment.
        assertFalse(publisher(q).publish(sealed(wakeRequired = false, measurement = null)))
        assertEquals(0, q.count())
    }

    @Test
    fun `a segment the signal filter rejected as overlap is not kept`() {
        val id = UUID.randomUUID()
        val refused = CollectionOutcome.NotCollected(id, "bleed")
        val q = FolderQueue(tmp.newFolder("q"))
        assertFalse(publisher(q).publish(sealed(outcome = refused, stageHistory = listOf(refused))))
        assertEquals(0, q.count())
    }

    @Test
    fun `audio beyond five seconds of speech is not kept and never truncated`() {
        val q = FolderQueue(tmp.newFolder("q"))
        // 5 s of speech plus one sample over, measured from the onset the seal froze.
        val onset = 1_600
        val pcm = ShortArray(onset + RecordingPublisher.MAX_SAMPLES + 1)
        assertFalse(publisher(q).publish(sealed(pcm = pcm, speechOnsetSample = onset)))
        assertEquals(0, q.count())
    }

    @Test
    fun `exactly five seconds of speech is kept`() {
        val q = FolderQueue(tmp.newFolder("q"))
        val onset = 1_600
        val pcm = ShortArray(onset + RecordingPublisher.MAX_SAMPLES)
        assertTrue(publisher(q).publish(sealed(pcm = pcm, speechOnsetSample = onset)))
        assertEquals(1, q.count())
    }

    @Test
    fun `the pre-speech prefix is dropped from the kept audio`() {
        val q = FolderQueue(tmp.newFolder("q"))
        val onset = 8_000
        publisher(q).publish(sealed(pcm = ShortArray(onset + 1_600) { 7 }, speechOnsetSample = onset))
        val json = org.json.JSONObject(String(q.recordings().single().metadata.readBytes()))
        val audio = json.getJSONObject("audio")
        assertEquals("only samples from speech onset travel", 1_600L, audio.getLong("retained_samples"))
        val wav = q.recordings().single().audio.readBytes()
        assertEquals(RecordingPublisher.WAV_HEADER_BYTES + 3_200L, wav.size.toLong())
    }

    @Test
    fun `the record no longer claims truncation facts`() {
        val q = FolderQueue(tmp.newFolder("q"))
        publisher(q).publish(sealed())
        val audio = org.json.JSONObject(String(q.recordings().single().metadata.readBytes())).getJSONObject("audio")
        assertFalse("truncated is retired", audio.has("truncated"))
        assertFalse("dropped_spans is retired", audio.has("dropped_spans"))
    }

    @Test
    fun `the twentieth recording of the day is kept`() {
        val q = FolderQueue(tmp.newFolder("q"))
        counters.kept = 19
        assertTrue(publisher(q).publish(sealed()))
        assertEquals(20, counters.kept)
    }

    @Test
    fun `the twenty-first recording of the day is discarded before anything is written`() {
        val q = FolderQueue(tmp.newFolder("q"))
        counters.kept = 20
        assertFalse(publisher(q).publish(sealed()))
        assertEquals("a discarded segment is not counted as kept", 20, counters.kept)
        assertEquals(0, q.count())
    }

    @Test
    fun `a misunderstood command is still kept`() {
        val q = FolderQueue(tmp.newFolder("q"))
        assertTrue(publisher(q).publish(sealed(executionOutcome = ExecutionOutcome.Failure)))
        assertEquals(1, q.count())
    }

    @Test
    fun `a segment whose route is not identified as headphones is not kept`() {
        // the Voice Sharing spec: only an input POSITIVELY identified as headphones or a headset is kept.
        // False (car kit, speaker, built-in mic, unknown) is discarded; the identification is
        // frozen on the context, and the mapping itself is ExternalMicrophoneRule's (real constants).
        val q = FolderQueue(tmp.newFolder("q"))
        val id = UUID.randomUUID()
        val s = sealed().let {
            SealedCapture(
                captureId = it.captureId,
                context = it.context.copy(routeShareable = false),
                pcm = it.pcm,
                sampleRateHz = it.sampleRateHz,
                wakeState = it.wakeState,
                wakeMeasurement = it.wakeMeasurement,
                outcome = it.outcome,
                stageHistory = it.stageHistory,
                translation = it.translation,
                asrInvocationModel = it.asrInvocationModel,
                routerInvocationModel = it.routerInvocationModel,
                executionOutcome = it.executionOutcome,
                allowanceMetadataCap = it.allowanceMetadataCap,
                speechOnsetSample = it.speechOnsetSample,
                cause = it.cause,
            )
        }
        assertFalse(publisher(q).publish(s))
        assertEquals(0, q.count())
    }

    @Test
    fun `the count only charges the local day it was kept on`() {
        counters.kept = 20
        counters.rollDay()
        val q = FolderQueue(tmp.newFolder("q"))
        assertTrue("a new local day starts at zero", publisher(q).publish(sealed()))
    }
}

class FakeDailyKeptCounters : KeptRecordingCounters {
    private var day = 0
    private val keptPerDay = mutableMapOf<Int, Int>()

    var kept: Int
        get() = keptPerDay.getOrDefault(day, 0)
        set(value) {
            keptPerDay[day] = value
        }

    fun rollDay() {
        day += 1
    }

    override fun keptToday(account: String): Int = keptPerDay.getOrDefault(day, 0)

    override fun recordKeep(account: String) {
        keptPerDay[day] = keptPerDay.getOrDefault(day, 0) + 1
    }
}
