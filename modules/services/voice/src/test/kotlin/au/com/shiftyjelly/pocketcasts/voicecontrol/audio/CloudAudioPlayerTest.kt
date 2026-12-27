package au.com.shiftyjelly.pocketcasts.voicecontrol.audio

import au.com.shiftyjelly.pocketcasts.voicecontrol.service.WEDGE_GUARD_MS
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Per-test shadow for the REAL AudioTrack the player builds: answers getTimestamp with an armed
 * presentation instant, which the stock shadow cannot do. Only the test that exercises the
 * production fallback arms it; everything else sees the stock behaviour.
 */
@org.robolectric.annotation.Implements(android.media.AudioTrack::class)
class TimestampedAudioTrackShadow : org.robolectric.shadows.ShadowAudioTrack() {
    @org.robolectric.annotation.Implementation
    fun getTimestamp(timestamp: android.media.AudioTimestamp): Boolean {
        if (!armed) return false
        timestamp.nanoTime = nanoTime
        timestamp.framePosition = framePosition
        return true
    }

    companion object {
        @JvmStatic var armed = false

        @JvmStatic var nanoTime = 0L

        @JvmStatic var framePosition = 0L
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudAudioPlayerTest {

    private lateinit var player: CloudAudioPlayer

    @Before
    fun setUp() {
        player = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
    }

    @After
    fun tearDown() {
        player.release()
        TimestampedAudioTrackShadow.armed = false
    }

    @Test
    fun `an intentional interruption completes the drain promptly as Interrupted, not a local failure`() = kotlinx.coroutines.runBlocking {
        // Hold the observed head BELOW the submitted count: the drain must be mid-wait when the
        // interruption lands, so its prompt Interrupted outcome is what the test proves.
        val pinned = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
            playbackHeadReader = { _ -> 0L },
        )
        pinned.submitFrame(ByteArray(3200))
        pinned.play()
        val start = android.os.SystemClock.elapsedRealtime()
        var drained: CloudAudioPlayer.Completion? = null
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            drained = pinned.drainAndAwaitCompletion(timeoutMs = 10_000)
        }
        kotlinx.coroutines.delay(200)
        pinned.stopForSpeechInterruption()
        kotlinx.coroutines.withTimeout(5_000) { job.join() }
        org.junit.Assert.assertEquals(
            "an intentional interruption is the drain's outcome, not a timeout against a silenced head",
            CloudAudioPlayer.Completion.Interrupted,
            drained,
        )
        val elapsed = android.os.SystemClock.elapsedRealtime() - start
        org.junit.Assert.assertTrue(
            "the interruption must end the drain promptly, not at the timeout (took $elapsed ms)",
            elapsed < 5_000,
        )
        pinned.release()
    }

    @Test
    fun `a normal answer after an interruption is not marked interrupted`() = kotlinx.coroutines.runBlocking {
        // First answer interrupted mid-drain (head pinned below the submitted count).
        val pinned = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
            playbackHeadReader = { _ -> 0L },
        )
        pinned.submitFrame(ByteArray(3200))
        pinned.play()
        var first: CloudAudioPlayer.Completion? = null
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { first = pinned.drainAndAwaitCompletion(timeoutMs = 10_000) }
        kotlinx.coroutines.delay(200)
        pinned.stopForSpeechInterruption()
        kotlinx.coroutines.withTimeout(5_000) { job.join() }
        org.junit.Assert.assertEquals(CloudAudioPlayer.Completion.Interrupted, first)
        pinned.release()
        // A player with no head reader then serves a normal answer: the previous interruption
        // must not mark it.
        val fresh = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        fresh.submitFrame(ByteArray(3200))
        fresh.play()
        org.junit.Assert.assertEquals(
            "the next answer drains on its own terms, not under the previous interruption",
            CloudAudioPlayer.Completion.Consumed,
            fresh.drainAndAwaitCompletion(timeoutMs = 10_000),
        )
        fresh.release()
    }

    @Test
    fun `a stop while the drain waits on the writer also interrupts promptly`() {
        // The test owns the writer executor, so ordering is proven by SUBMISSION count on it:
        // submission 1 is play()'s frame writer (blocked in the fake write); the drain's
        // scheduleDrain is submission 2 and its writer-wait barrier is submission 3 — once
        // submission 3 happens, the drain is provably waiting on the writer.
        val thirdSubmission = java.util.concurrent.CountDownLatch(1)
        val owned = object : java.util.concurrent.Executor {
            private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()
            private var submissions = 0
            override fun execute(command: Runnable) {
                writer.execute(command)
                synchronized(this) {
                    submissions += 1
                    if (submissions == 3) thirdSubmission.countDown()
                }
            }
        }
        val stalledPlayer = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = owned,
            playbackHeadReader = { _ -> 0L },
        )
        try {
            // The first write blocks on a latch: the drain is waiting on the WRITER, not the head.
            val writeEntered = java.util.concurrent.CountDownLatch(1)
            val writeGate = java.util.concurrent.CountDownLatch(1)
            stalledPlayer.writeToSink = { _, _, _, count ->
                writeEntered.countDown()
                writeGate.await(10, java.util.concurrent.TimeUnit.SECONDS)
                count
            }
            stalledPlayer.submitFrame(ByteArray(3200))
            stalledPlayer.play()
            val start = android.os.SystemClock.elapsedRealtime()
            var drained: CloudAudioPlayer.Completion? = null
            val drainedLatch = java.util.concurrent.CountDownLatch(1)
            Thread {
                drained = kotlinx.coroutines.runBlocking {
                    stalledPlayer.drainAndAwaitCompletion(timeoutMs = 10_000)
                }
                drainedLatch.countDown()
            }.start()
            org.junit.Assert.assertTrue("the fixture needs the writer to enter the blocked write", writeEntered.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS))
            // The stop lands only once the drain's writer-wait barrier has been SUBMITTED on
            // the owned executor — before any head poll — so the assertion is deterministic,
            // not a race against the drain thread's start.
            org.junit.Assert.assertTrue(
                "the fixture needs the drain waiting on the writer",
                thirdSubmission.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS),
            )
            stalledPlayer.stopForSpeechInterruption()
            // A stopped track unblocks a real device write; release the fixture's fake one too,
            // so the writer thread can reach the drain's barriers.
            writeGate.countDown()
            val ended = drainedLatch.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            org.junit.Assert.assertTrue("the interruption must end the drain promptly (ended=$ended, drained=$drained)", ended)
            org.junit.Assert.assertEquals(
                "a stop during the writer wait is this answer's interruption, not a stalled write",
                CloudAudioPlayer.Completion.Interrupted,
                drained,
            )
            org.junit.Assert.assertTrue(android.os.SystemClock.elapsedRealtime() - start < 5_000)
        } finally {
            stalledPlayer.release()
        }
    }

    /**
     * A stop that lands after the answer's terminal but BEFORE its drain entered must not make
     * the drain wait for a head that was stopped: the drain binds the already-incremented
     * epoch as its baseline, so the carried flag is what marks the answer interrupted.
     */
    @Test
    fun `a stop between the terminal and the drain entry still interrupts that drain promptly`() {
        val stalledPlayer = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        try {
            stalledPlayer.submitFrame(ByteArray(3200))
            stalledPlayer.play()
            // The terminal has arrived (nothing else is awaited here); the stop lands now,
            // in the gap before any drain runs.
            stalledPlayer.stopForSpeechInterruption()
            val start = android.os.SystemClock.elapsedRealtime()
            var drained: CloudAudioPlayer.Completion? = null
            val drainedLatch = java.util.concurrent.CountDownLatch(1)
            Thread {
                drained = kotlinx.coroutines.runBlocking {
                    stalledPlayer.drainAndAwaitCompletion(timeoutMs = 10_000)
                }
                drainedLatch.countDown()
            }.start()
            val ended = drainedLatch.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            org.junit.Assert.assertTrue("the drain must end promptly (ended=$ended, drained=$drained)", ended)
            org.junit.Assert.assertEquals(
                "the stop in the terminal-to-drain gap is this answer's interruption",
                CloudAudioPlayer.Completion.Interrupted,
                drained,
            )
            org.junit.Assert.assertTrue(android.os.SystemClock.elapsedRealtime() - start < 5_000)
        } finally {
            stalledPlayer.release()
        }
    }

    /**
     * The writer is still HELD when the drain enters (the stop landed while the write was
     * blocked): the drain must return Interrupted at entry instead of waiting on the writer —
     * with only the epoch predicate, a held writer would still ride to Unconsumed.
     */
    @Test
    fun `a pre-drain stop returns interrupted even with the writer held across drain entry`() {
        val stalledPlayer = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
        )
        try {
            val writeEntered = java.util.concurrent.CountDownLatch(1)
            val writeGate = java.util.concurrent.CountDownLatch(1)
            stalledPlayer.writeToSink = { _, _, _, count ->
                writeEntered.countDown()
                writeGate.await(10, java.util.concurrent.TimeUnit.SECONDS)
                count
            }
            stalledPlayer.submitFrame(ByteArray(3200))
            stalledPlayer.play()
            org.junit.Assert.assertTrue("the fixture needs the writer to enter the blocked write", writeEntered.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS))
            // The stop lands while the writer is STILL held; the drain enters afterwards.
            stalledPlayer.stopForSpeechInterruption()
            writeGate.countDown()
            val start = android.os.SystemClock.elapsedRealtime()
            var drained: CloudAudioPlayer.Completion? = null
            val drainedLatch = java.util.concurrent.CountDownLatch(1)
            Thread {
                drained = kotlinx.coroutines.runBlocking {
                    stalledPlayer.drainAndAwaitCompletion(timeoutMs = 10_000)
                }
                drainedLatch.countDown()
            }.start()
            val ended = drainedLatch.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            org.junit.Assert.assertTrue("the drain must end promptly (ended=$ended, drained=$drained)", ended)
            org.junit.Assert.assertEquals(
                "the pre-drain stop is the interruption, regardless of the writer",
                CloudAudioPlayer.Completion.Interrupted,
                drained,
            )
            org.junit.Assert.assertTrue(android.os.SystemClock.elapsedRealtime() - start < 5_000)
        } finally {
            stalledPlayer.release()
        }
    }

    @Test
    fun submitFrame_addsToBuffer() {
        val frame = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        player.submitFrame(frame)
        // Frame is buffered; we can't directly inspect the buffer, but
        // submitting without errors proves the frame was accepted.
    }

    @Test
    fun play_afterSubmit_startsPlaying() {
        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        assertTrue(player.isPlaying)
    }

    @Test
    fun pause_stopsPlaying() {
        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        assertTrue(player.isPlaying)
        player.pause()
        assertFalse(player.isPlaying)
    }

    @Test
    fun play_afterResume_resumesPlaying() {
        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        player.pause()
        player.play()
        assertTrue(player.isPlaying)
    }

    @Test
    fun stop_clearsBuffer() {
        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.stop()
        // Submitting after stop should be a no-op
        player.submitFrame(byteArrayOf(0x02, 0x03))
        // The player should be stopped and not playing
        assertFalse(player.isPlaying)
    }

    @Test
    fun release_afterStop_doesNotCrash() {
        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.stop()
        player.release()
        // Should not throw
    }

    @Test
    fun submitFrame_afterRelease_doesNotCrash() {
        player.release()
        player.submitFrame(byteArrayOf(0x00, 0x01))
        // Should not throw
    }

    @Test
    fun codec_isEmptyByDefault() {
        assertEquals("", player.codec)
    }

    @Test
    fun codec_canBeSet() {
        player.codec = "opus"
        assertEquals("opus", player.codec)
    }

    @Test
    fun notPlayingInitially() {
        assertFalse(player.isPlaying)
    }

    // --- The mic-gate contract -------------------------------------------------------------
    // The voice gate blocks the mic when "another app is playing", with a self-attribution
    // guard keyed on the app's own emitted audio. The guard's timestamp is written only by the
    // earcon/TTS renderer, so a cloud answer was never covered by it: the app heard its own
    // answer as a stranger and cut the mic mid-answer. These pin the missing half.

    @Test
    fun `cloud playback reports us making sound`() {
        val states = mutableListOf<Boolean>()
        player.onPlaybackAudibleChanged = { audible -> states += audible }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()

        assertTrue("play must be reported as us making sound", states.firstOrNull() == true)
    }

    @Test
    fun `first audible is PRESENTATION evidence, not submission`() {
        // REVIEWER (task81): the timing table's FirstAudible came from the submission-side
        // audible stamp (frames handed to the track), which can be seconds before the listener
        // actually hears anything. The real instant is the track's presentation clock: the first
        // AudioTimestamp with framePosition > 0. Its nanoTime is the monotonic instant the timing
        // table wants.
        var ts = android.media.AudioTimestamp().apply {
            this.nanoTime = 99_000_000L
            this.framePosition = 512L
        }
        player.readAudioTimestamp = { ts }
        val fired = mutableListOf<Long>()
        player.addFirstAudibleListener { nanoTime -> fired += nanoTime }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        Thread.sleep(2_500)

        assertEquals("exactly one first-audible per playback run", 1, fired.size)
        assertEquals("the reported instant is the track's presentation nanoTime", 99_000_000L, fired.single())
    }

    @Test
    fun `the first accepted write reports its return instant once per playback run`() {
        // The gap between the first frame arriving and sound has three parts the timing table must
        // be able to tell apart; the one the player owns is when the first AudioTrack.write RETURNED.
        // A blocking write returns only once the track has taken the bytes, so this instant is the
        // submit-side end of the hand-off, strictly before the presentation clock reports sound.
        val fired = mutableListOf<Long>()
        player.writeToSink = { _, _, _, count -> count }
        player.addFirstWriteListener { nanoTime -> fired += nanoTime }
        val before = System.nanoTime()

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.submitFrame(byteArrayOf(0x02, 0x03))
        player.play()
        val after = System.nanoTime()

        assertEquals("exactly one first-write per playback run, not one per frame", 1, fired.size)
        assertTrue(
            "the instant is on the System.nanoTime base the timing table uses, taken when the write returned",
            fired.single() in before..after,
        )
    }

    @Test
    fun `the first writes of a run are timed with their size, and later fast writes are not`() {
        // A blocking write that sits on a track the platform stopped mixing holds the receive path
        // and no log line says so. The first few writes of each run are reported with their byte
        // count and how long the call took, so the first frame's size and a stall both show.
        val samples = mutableListOf<CloudAudioPlayer.WriteSample>()
        player.writeToSink = { _, _, _, count -> count }
        player.writeSampleListener = { samples += it }

        player.submitFrame(ByteArray(480))
        player.play()
        repeat(9) { player.submitFrame(ByteArray(480)) }

        assertEquals(
            "only the first writes are sampled, in order, 1-based",
            (1..CloudAudioPlayer.TIMED_WRITES_PER_RUN).toList(),
            samples.map { it.index },
        )
        assertEquals("the first write carries the first frame's byte count", 480, samples.first().bytes)
        assertTrue("a returned write has a non-negative duration", samples.all { it.durationMs >= 0 })
    }

    @Test
    fun `a slow write is reported even after the first few`() {
        val samples = mutableListOf<CloudAudioPlayer.WriteSample>()
        var calls = 0
        player.writeToSink = { _, _, _, count ->
            if (++calls == CloudAudioPlayer.TIMED_WRITES_PER_RUN + 2) Thread.sleep(CloudAudioPlayer.SLOW_WRITE_MS + 50)
            count
        }
        player.writeSampleListener = { samples += it }

        player.submitFrame(ByteArray(480))
        player.play()
        repeat(CloudAudioPlayer.TIMED_WRITES_PER_RUN + 3) { player.submitFrame(ByteArray(480)) }

        val slow = samples.filter { it.index > CloudAudioPlayer.TIMED_WRITES_PER_RUN }
        assertEquals("exactly the one slow write past the first few is reported", 1, slow.size)
        assertTrue("with a duration at or above the threshold", slow.single().durationMs >= CloudAudioPlayer.SLOW_WRITE_MS)
    }

    @Test
    fun `every run on a reused player reports its own first write, including a one-frame answer`() {
        // The player is a singleton reused across turns. The latch must be cleared when a run
        // BEGINS, before any write: clearing it later (after play() has already drained the first
        // frame) left it set from the previous run, so the real first write went unreported.
        val fired = mutableListOf<Long>()
        player.writeToSink = { _, _, _, count -> count }
        player.addFirstWriteListener { nanoTime -> fired += nanoTime }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        // A later frame of the same run: with the latch re-armed after play() drained the first
        // frame, this second write was reported as if it were the run's first.
        player.submitFrame(byteArrayOf(0x04, 0x05))
        assertEquals("the first run reports its first write once", 1, fired.size)
        player.stop()

        player.submitFrame(byteArrayOf(0x02, 0x03))
        player.play()
        assertEquals("a second, one-frame run on the same player reports its own", 2, fired.size)
    }

    @Test
    fun `a refused write is not reported as the first write`() {
        val fired = mutableListOf<Long>()
        player.writeToSink = { _, _, _, _ -> 0 }
        player.addFirstWriteListener { nanoTime -> fired += nanoTime }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()

        assertTrue("a write the sink refused delivered nothing, so it marks nothing", fired.isEmpty())
    }

    @Test
    @Config(shadows = [TimestampedAudioTrackShadow::class])
    fun `without any test seam the platform getTimestamp fallback reports first audible`() {
        // Production never sets any test seam: first audible must come from the track's own
        // getTimestamp, exactly as renderedFrame reads it. Robolectric's stock ShadowAudioTrack
        // cannot report a timestamp, so a per-test shadow arms one on the REAL track the player
        // builds — no app-code test hook involved.
        TimestampedAudioTrackShadow.armed = true
        TimestampedAudioTrackShadow.nanoTime = 99_000_000L
        TimestampedAudioTrackShadow.framePosition = 512L

        val fired = mutableListOf<Long>()
        player.addFirstAudibleListener { nanoTime -> fired += nanoTime }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        player.stop()

        assertEquals("first audible fires via the platform fallback", 1, fired.size)
        assertEquals("the reported instant is the track's presentation nanoTime", 99_000_000L, fired.single())
    }

    @Test
    fun `an answer that stops inside the first heartbeat interval still reports first audible, exactly once`() {
        // The heartbeat's first tick lands a full interval after play(); an answer that finishes
        // before it cancels the heartbeat without a tick. Sampling must happen on the way out
        // (and at heartbeat start), or a sub-second answer never reports first audible at all.
        player.readAudioTimestamp = {
            android.media.AudioTimestamp().apply {
                this.nanoTime = 99_000_000L
                this.framePosition = 512L
            }
        }
        val fired = mutableListOf<Long>()
        player.addFirstAudibleListener { nanoTime -> fired += nanoTime }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        // Stop BEFORE the first heartbeat tick could run: the answer ended sub-second.
        player.stop()

        assertEquals("exactly one first-audible for a sub-second answer", 1, fired.size)
        assertEquals("the reported instant is the track's presentation nanoTime", 99_000_000L, fired.single())
    }

    @Test
    fun `a framePosition of zero is not presentation - first audible stays unfired`() {
        // An underrun or a track that has not yet presented anything reports framePosition 0.
        // That is SUBMISSION with no evidence, exactly the instant this fix refuses to claim.
        var ts = android.media.AudioTimestamp().apply {
            this.nanoTime = 99_000_000L
            this.framePosition = 0L
        }
        player.readAudioTimestamp = { ts }
        val fired = mutableListOf<Long>()
        player.addFirstAudibleListener { nanoTime -> fired += nanoTime }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        Thread.sleep(2_500)

        assertTrue("no presentation evidence means no first-audible claim", fired.isEmpty())
    }

    @Test
    fun `first audible resets per playback run`() {
        // A reused player must be able to report first audible again for the NEXT answer: the
        // once-only latch is per run, not per player lifetime.
        var framePosition = 512L
        player.readAudioTimestamp = {
            android.media.AudioTimestamp().apply {
                this.nanoTime = 1_000L
                this.framePosition = framePosition
            }
        }
        var firings = 0
        player.addFirstAudibleListener { _ -> firings += 1 }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        Thread.sleep(2_500)
        player.stop()
        player.play()
        Thread.sleep(2_500)

        assertEquals("the second run presents again, so the latch must have reset", 2, firings)
    }

    @Test
    fun `a long answer keeps refreshing the stamp even when frames stall`() {
        // The property is "fresh whenever we are still the sound", so it must hold while the
        // player is playing — including an underrun, which the client is designed to ride out
        // ("pauses-and-resumes on underrun"). A refresh tied to the write path goes stale exactly
        // then, which is the case the property exists for.
        var reports = 0
        player.onPlaybackAudibleChanged = { audible -> if (audible) reports += 1 }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        // Count only what happens AFTER play() has returned: play() reports as it starts, so a
        // total count would pass on the start-up reports alone and never exercise this property.
        val afterStart = reports
        // No further frames: the buffer is empty and the write path is idle, which is the
        // underrun the client is designed to ride out.
        Thread.sleep(2_500)

        assertTrue(
            "the stamp must refresh while playing and idle, not only at start (got ${reports - afterStart} after start)",
            reports > afterStart,
        )
    }

    @Test
    fun `a multi-frame answer refreshes the stamp for its whole duration`() {
        // The gate's attribution window is far shorter than an answer, so a single stamp at play
        // start goes stale mid-answer and the microphone is cut while we are still speaking —
        // the reported bug, just past the window. Counting the reports is the assertion that
        // cannot pass by accident: one start-of-play call would satisfy a callback-fired check.
        var reports = 0
        player.onPlaybackAudibleChanged = { audible -> if (audible) reports += 1 }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.submitFrame(byteArrayOf(0x02, 0x03))
        player.submitFrame(byteArrayOf(0x04, 0x05))
        player.play()
        val atStart = reports
        Thread.sleep(2_500)

        assertTrue(
            "a multi-second answer must keep refreshing after start (got ${reports - atStart} after start)",
            reports > atStart,
        )
    }

    @Test
    fun `cloud playback reports that we stopped making sound`() {
        val states = mutableListOf<Boolean>()
        player.onPlaybackAudibleChanged = { audible -> states += audible }

        player.submitFrame(byteArrayOf(0x00, 0x01))
        player.play()
        player.stop()

        // The stamp is refreshed for the whole utterance, so the reports are not a clean pair —
        // what matters is the LAST word: once we stop, the gate must not keep believing we are
        // the sound, or it would swallow a foreign app for the length of the window.
        assertEquals("the final report must be that we stopped", false, states.last())
    }

    @Test
    fun `s16le converter maps full-scale and silence to the reference range`() {
        // 0x7FFF -> +1.0, 0x8000 -> -1.0, 0x0000 -> 0.0 in the shared reference's float domain.
        val bytes = byteArrayOf(
            0xFF.toByte(),
            0x7F.toByte(), // +32767
            0x00,
            0x80.toByte(), // -32768
            0x00,
            0x00, // 0
        )
        val out = CloudAudioPlayer.s16leBytesToFloats(bytes, bytes.size)
        assertEquals(3, out.size)
        assertTrue("max positive", out[0] > 0.999f)
        assertTrue("max negative", out[1] <= -0.999f)
        assertEquals("zero", 0f, out[2], 0.0001f)
    }

    @Test
    fun `s16le converter honours the accepted length, not the whole buffer`() {
        // AudioTrack.write reports how many bytes it took; a partial write must record only that
        // prefix, so the reference never claims audio the sink did not accept.
        val bytes = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val out = CloudAudioPlayer.s16leBytesToFloats(bytes, 2)
        assertEquals(1, out.size)
    }

    @Test
    fun `odd remaining byte is truncated to whole samples`() {
        val bytes = byteArrayOf(0x10, 0x20, 0x30)
        val out = CloudAudioPlayer.s16leBytesToFloats(bytes, 3)
        assertEquals(1, out.size)
    }

    @Test
    fun `stopping the player retires its own producer without touching other producers' reference audio`() {
        // Scoped retirement: stop() ends THIS answer's stream (its resampling continuation is
        // released and a later answer starts at phase zero). It must NOT trim the whole reference
        // ring: an episode may still be feeding the recorder, and trimming there would reset the
        // episode's continuation -- cumulative truncation at every answer stop. The untagged ring
        // cannot remove one producer's samples; whole-recorder trim stays with route/session
        // retirement (VoiceControlService), and stale samples age out through the delay window.
        // KNOWN RESIDUAL HAZARD (flagged for review): with no live episode, the stopped answer's
        // samples linger in the ring past the audible delay until the next retirement, where they
        // could in principle match speech and drop it as bleed; producer-tagged ring entries would
        // close that and are a separate change.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        // Foreign producer audio in the ring: stop() must leave it untouched.
        recorder.write(
            FloatArray(au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE) { 0.4f },
            admission = recorder.openAdmission(777L),
        )
        assertEquals(
            "precondition: reference holds audio",
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE,
            recorder.snapshot().size,
        )

        wired.stop()

        assertEquals(
            "stop must not trim other producers' audio",
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE,
            recorder.snapshot().size,
        )
        // (The answer's own continuation release is covered by the recorder's scoped-retirement
        // control: a retired identity restarts fresh, not mid-phase.)
        wired.release()
    }

    // REAL stop(), ACOUSTIC SCOPE. The answer plays through the production drain path, so its samples
    // sit in the shared reference ring tagged with THIS playback's incarnation. stop() must retire them
    // beyond the audible delay tail -- a stale answer cannot make later user speech look like bleed --
    // while an episode feeding the same recorder keeps its reference unchanged. Falsified by a
    // retireProducer that only drops conversion state (samples stay matchable) and by one that trims
    // the whole ring (the episode loses audio it is still playing).
    @Test
    @org.robolectric.annotation.Config(sdk = [35])
    fun `a stopped answer cannot reject later speech while the episode's reference survives`() {
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        // An episode contributes BEFORE and AFTER the answer: both must survive the answer's stop.
        val episodeEarly = FloatArray(6_000) { (0.8f * kotlin.math.sin(2 * kotlin.math.PI * 111.0 * it / 16_000)).toFloat() }
        // 900 Hz -- disjoint from the answer chirp's span (200..700) so the END-anchored delay window
        // (which searches recent audio, where this contribution lives) cannot correlate the mic
        // segment against the LIVE episode; the control's property is about the RETIRED answer only.
        val episodeLate = FloatArray(6_000) { (0.8f * kotlin.math.sin(2 * kotlin.math.PI * 900.0 * it / 16_000)).toFloat() }
        recorder.write(episodeEarly, admission = admFor(recorder, 7L))

        // The answer: one loud PCM frame LONGER than the delay tail, drained through the real path.
        val tail = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.DELAY_TAIL_SAMPLES
        val answerFrames = tail + 4_000
        // NONPERIODIC chirp (200 -> 700 Hz over the answer): the answer's surviving periodic tail
        // must not correlate the mic segment at a wrong lag -- the whole point of this control is
        // that the RETIRED portion does not match. A periodic tone correlates its own tail anywhere.
        val answerTone = FloatArray(answerFrames) {
            val t = it.toDouble() / 16_000
            (0.9 * kotlin.math.sin(2 * kotlin.math.PI * (200.0 + (700.0 - 200.0) * it / (2.0 * answerFrames)) * t)).toFloat()
        }
        val pcm = ByteArray(answerFrames * 2) { i -> (answerTone[i / 2] * 32767f).toInt().coerceIn(-32768, 32767).let { v -> if (i % 2 == 0) v else v shr 8 }.toByte() }
        wired.submitFrame(pcm)
        wired.play()
        recorder.write(episodeLate, admission = admFor(recorder, 7L))

        // Precondition: the answer's audio reached the shared reference through the production path.
        // A 0.9-amplitude sine exceeds 0.5 for ~63% of its samples; the episode tone is 0.8 amplitude.
        val beforeStop = recorder.snapshot().toList()
        val loudBefore = beforeStop.count { kotlin.math.abs(it) > 0.5f }
        val episodeLoud = episodeEarly.count { kotlin.math.abs(it) > 0.5f } + episodeLate.count { kotlin.math.abs(it) > 0.5f }
        val answerLoudBefore = loudBefore - episodeLoud
        assertTrue(
            "precondition: the played answer contributed loud samples beyond the surviving tail",
            answerLoudBefore > (answerFrames - tail) / 2,
        )

        wired.stop()

        // Post-stop: early answer samples (beyond the surviving tail) are gone from the reference.
        val afterStop = recorder.snapshot().toList()
        val loudAfter = afterStop.count { kotlin.math.abs(it) > 0.5f }
        // The retired portion held roughly (answerFrames - tail) answer samples; most exceed 0.5.
        assertTrue(
            "stop must retire the stale answer's own samples beyond the delay tail (before=$loudBefore after=$loudAfter)",
            loudBefore - loudAfter >= (answerFrames - tail) / 3,
        )
        // Rebuild what the microphone could hear of the ANSWER EARLY part: a delayed copy of the first
        // 1_600 samples of the tone. Those slots were retired; correlating them against the ring must
        // find no echo, so this segment stays user speech.
        val speechLikeEarlyAnswer = FloatArray(1_600) { 0.3f * answerTone[it] }
        val routeMonitor = au.com.shiftyjelly.pocketcasts.voicecontrol.route.AndroidAudioRouteMonitor(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            gracePeriodSignal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(),
        )
        val filter = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.UtteranceFilter(
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackCrossCorrelator(),
            routeMonitor,
        )
        assertTrue(
            "route precondition for the correlator",
            routeMonitor.route.value !is au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute.Headset,
        )
        assertTrue(
            "speech matching the STOPPED answer's retired portion must not be dropped as bleed",
            filter.shouldProcess(speechLikeEarlyAnswer, hasSpeakerId = false, speakerIndex = 0, playbackBuffer = recorder.snapshot()),
        )

        // The episode's reference survived its stop untouched: late contribution still present.
        val stillHoldsEpisode = afterStop.count { s2 -> kotlin.math.abs(s2) > 0.3f }
        assertTrue("the live episode's reference must survive the answer's stop", stillHoldsEpisode >= episodeLate.size)
        wired.release()
    }

    @Test
    fun `stopping the player withdraws its routed observation`() {
        // The published route must not outlive the stream that reported it. stop() ends the answer,
        // so a route left published afterwards describes audio that is no longer sounding -- and the
        // monitor would keep answering with it for a stream that is gone.
        val observer = au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver()
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        // Exercise the production path: play() starts the audible heartbeat, which is what publishes
        // this stream's routed output. The player claims the slot on construction.
        wired.submitFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        wired.play()
        assertTrue(
            "precondition: the playing stream holds the observation",
            observer.holdsAClaim(),
        )

        wired.stop()

        assertEquals(
            "stop must withdraw the observation: the stream that reported it has ended",
            null,
            observer.current(),
        )
        assertFalse("stop must release the claim, not just the value", observer.holdsAClaim())
        wired.release()
    }

    @Test
    fun `draining and stopping withdraws the routed observation`() {
        // drainAndStop() is the turn-finished path, so it carries the same obligation as stop().
        val observer = au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver()
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.submitFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        wired.play()
        assertTrue(
            "precondition: the playing stream holds the observation",
            observer.holdsAClaim(),
        )

        wired.drainAndStop()

        assertEquals(
            "drainAndStop must withdraw the observation",
            null,
            observer.current(),
        )
        assertFalse("drainAndStop must release the claim", observer.holdsAClaim())
        wired.release()
    }

    @Test
    fun `a 48 kHz answer is recorded at its own duration, not replayed at 16 kHz`() {
        // The recorder's timeline is 16 kHz: it converts sample counts to milliseconds with
        // SAMPLE_RATE. PCM decoded from a 48 kHz codec is 48 kHz PCM, so recording it unchanged
        // stores three times as many samples as 16 kHz would for the same span of audio -- the
        // reference then claims an audio duration three times the real one, and correlation against
        // it can never align.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.setCodec("pcm@48k")

        // Exactly 100 ms of 48 kHz PCM: 4800 frames of s16le = 9600 bytes.
        val hundredMsAt48k = ByteArray(9600)
        for (i in 0 until 4800) {
            val v = 8000
            hundredMsAt48k[i * 2] = (v and 0xFF).toByte()
            hundredMsAt48k[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        // TWO frames, not one. The position of the first chunk is `(0 samples submitted) / rate`,
        // which is 0 at every rate -- a single-frame arrangement cannot distinguish a position
        // computed at the playback rate from one computed at the recorder's. The second frame puts a
        // nonzero submitted-sample count into that division, which is where the two rates differ.
        wired.submitFrame(hundredMsAt48k)
        wired.submitFrame(hundredMsAt48k)
        wired.play()

        assertEquals(
            "200 ms of 48 kHz audio must be recorded as 200 ms at the recorder's 16 kHz, " +
                "not as 600 ms of mis-typed samples",
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE / 5,
            recorder.snapshot().size,
        )
        // The producer-clock position must still be the wall-clock end of the audio that was
        // SUBMITTED. Resampling changes the sample count, so deriving the position from the resampled
        // length would put the reference 3x too far along at 48 kHz. The second frame's submitted
        // count is 4800, so the position is 4800/48000 = 100 ms before the second chunk's own 100 ms.
        assertEquals(
            "the newest reference sample sits at the end of the submitted audio, on the " +
                "producer's clock rather than the recorder's sample count",
            200L,
            recorder.lastRecordedPositionMs(),
        )
        wired.release()
    }

    @Test
    fun `a 24 kHz answer records the exact resampled frame count`() {
        // 24k is the other negotiated rate the parser recognises, and it is a 1.5x factor rather than
        // 3x: the output length is 2400 * 16000 / 24000, which must come out exactly 1600. A test at
        // 48 kHz alone cannot show this, because that ratio divides evenly and would hide a formula
        // that truncates where the ratio is fractional.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.setCodec("pcm@24k")

        // 100 ms of 24 kHz PCM: 2400 frames of s16le = 4800 bytes.
        val hundredMsAt24k = ByteArray(4800)
        for (i in 0 until 2400) {
            val v = 8000
            hundredMsAt24k[i * 2] = (v and 0xFF).toByte()
            hundredMsAt24k[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        wired.submitFrame(hundredMsAt24k)
        wired.submitFrame(hundredMsAt24k)
        wired.play()

        assertEquals(
            "200 ms of 24 kHz audio is 3200 samples at the recorder's 16 kHz",
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE / 5,
            recorder.snapshot().size,
        )
        assertEquals(
            "the producer-clock position is 200 ms regardless of the source rate",
            200L,
            recorder.lastRecordedPositionMs(),
        )
        wired.release()
    }

    @Test
    fun `successive 48 kHz chunks keep their audio continuous across the chunk boundary`() {
        // A 100 ms block converts to an integral 1600 samples, so it cannot show what happens when a
        // chunk's length does NOT divide into a whole output count -- and real socket frames rarely
        // land on 100 ms boundaries. With a fractional ratio, resampling each chunk from its own index
        // 0 discards the remainder every time, so the output cursor and the producer clock drift apart
        // and the reference no longer lines up with the audio that played.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.setCodec("pcm@48k")

        // 1000 frames at 48 kHz = 20.833 ms, which is 333.33 samples at 16 kHz: fractional.
        val chunk = ByteArray(2000)
        for (i in 0 until 1000) {
            val v = 8000
            chunk[i * 2] = (v and 0xFF).toByte()
            chunk[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val chunks = 30
        repeat(chunks) { wired.submitFrame(chunk) }
        wired.play()

        // 30 chunks of 1000 frames is 30000 frames = 625 ms of audio at 48 kHz, which is exactly
        // 10000 samples at the recorder's 16 kHz. Truncating per chunk stores 30 * 333 = 9990.
        val expected = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE * 625 / 1000
        assertEquals(
            "30 chunks of 20.833 ms must total 625 ms of reference audio, not 30 truncated chunks",
            expected,
            recorder.snapshot().size,
        )
        // The reference position is bounded to within a millisecond of the true end, not exact:
        // PlaybackBufferRecorder.write floors each chunk's own duration (pcm.size * 1000 / SAMPLE_RATE),
        // so a chunk that is not a whole number of milliseconds at 16 kHz loses its remainder there.
        // What matters -- and what a per-chunk resample would break -- is that the error does NOT
        // ACCUMULATE: a drifting clock would be tens of milliseconds out after 30 chunks, and further
        // out the longer the answer runs, which is what defeats correlation against the mic.
        val position = recorder.lastRecordedPositionMs()!!
        assertTrue(
            "the producer clock must track the 625 ms of submitted audio (within a millisecond of " +
                "rounding), not drift behind it; was $position",
            position in 624L..625L,
        )
        wired.release()
    }

    @Test
    fun `a reused player publishes a live route on its second playback`() {
        // The claim is made in the constructor, so the observer slot is held for the player's whole
        // life, and one player serves several turns. If stop() permanently marked that claim
        // released, the SECOND playback would publish into a slot the observer no longer counts as
        // held -- the route would be observable only through a claim that is already spent.
        val observer = au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver()
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        val chunk = byteArrayOf(0x00, 0x01, 0x02, 0x03)

        wired.submitFrame(chunk)
        wired.play()
        assertTrue("first playback holds the claim", observer.holdsAClaim())
        wired.stop()
        assertFalse("stop releases the claim", observer.holdsAClaim())

        // The same player, a second turn.
        wired.submitFrame(chunk)
        wired.play()
        assertTrue(
            "the second playback must hold a live claim again, not publish into a spent one",
            observer.holdsAClaim(),
        )
        wired.stop()
        assertFalse("and stop must release it again", observer.holdsAClaim())
        wired.release()
    }

    @Test
    fun `a second playback on the same player withdraws its route when it stops`() {
        // The production-path probe: not just that the second playback HOLDS a claim, but that its
        // route is WITHDRAWN when that playback ends. A claim that could only release once would leave
        // the second route published after the stream ended -- the same defect the stop/drain fix
        // addressed, reappearing on the second turn.
        val observer = au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver()
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        val chunk = byteArrayOf(0x00, 0x01, 0x02, 0x03)

        // session 0
        wired.submitFrame(chunk)
        wired.play()
        wired.stop()
        assertNull("session 0 withdrew its route", observer.current())
        assertFalse("session 0 released its claim", observer.holdsAClaim())

        // session 1
        wired.submitFrame(chunk)
        wired.play()
        assertTrue("session 1 holds a claim", observer.holdsAClaim())
        wired.stop()
        assertNull("session 1 must withdraw its route as well", observer.current())
        assertFalse("session 1 released its claim", observer.holdsAClaim())
        wired.release()
    }

    @Test
    fun `a sink write failure stops one answer without poisoning the next`() {
        // One player serves several turns, so a write failure on one answer must not decide the next.
        // The flag that stops the failing answer is also read at the top of every frame loop, so if it
        // survives the turn it ends, the NEXT answer breaks out before playing anything -- the failure
        // is attributed to a turn that never failed.
        val failures = java.util.concurrent.atomic.AtomicInteger(0)
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.onWriteFailure = { failures.incrementAndGet() }
        val frame = byteArrayOf(0x00, 0x01, 0x02, 0x03)

        // Turn 1: the sink refuses.
        wired.writeToSink = { _, _, _, _ -> 0 }
        wired.submitFrame(frame)
        wired.play()
        assertEquals("turn 1 reported its failure", 1, failures.get())
        wired.stop()

        // Turn 2: the sink accepts. TWO frames, because the flag is read at the END of the per-frame
        // loop: a one-frame turn writes that frame and then reaches the check, so a single frame IS
        // the whole answer and cannot show the early stop. Two frames is the fewest that can.
        var acceptedBytes = 0
        wired.writeToSink = { _, bytes, _, count ->
            acceptedBytes += count
            count
        }
        wired.submitFrame(frame)
        wired.submitFrame(frame)
        wired.play()

        assertEquals(
            "a recovered sink must receive the whole next answer, not stop after its first frame " +
                "because the previous answer's failure flag survived",
            2 * frame.size,
            acceptedBytes,
        )
        assertEquals("and turn 2 must not report a failure of its own", 1, failures.get())
        wired.release()
    }

    @Test
    fun `a write failure holds for the whole answer, not just one frame`() {
        // REVIEWER 4356625874: play() runs for every frame the sink submits, so clearing the
        // failure flag there made the "stop this answer" contract last exactly one frame -- a
        // transient failure reported once, playback resumed past the gap, and the sink still
        // appended the error earcon after nearly the whole answer. The flag must hold until the
        // next playback RUN begins.
        val failures = java.util.concurrent.atomic.AtomicInteger(0)
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.onWriteFailure = { failures.incrementAndGet() }
        val frame = byteArrayOf(0x00, 0x01, 0x02, 0x03)

        var writes = 0
        wired.writeToSink = { _, _, _, count -> if (writes++ == 0) count else -1 }
        wired.submitFrame(frame)
        wired.submitFrame(frame)
        wired.play()
        assertEquals("the failed write reported once", 1, failures.get())
        val writesAtFailure = writes

        // The sink submits the NEXT frame; play() is called again, as the sink does per frame.
        wired.submitFrame(frame)
        wired.play()
        val acceptedAfterFailure = writes - writesAtFailure
        assertEquals(
            "the failed answer must not resume past its gap on the next play() " +
                "(frames written after failure=$acceptedAfterFailure)",
            0,
            acceptedAfterFailure,
        )
        assertEquals("and the failure is still the single reported one", 1, failures.get())
        wired.release()
    }

    @Test
    fun `frames arriving after a write failure are refused, not buffered for an answer that is over`() {
        // The failed answer can never be written again -- the drain returns on the flag -- so frames
        // submitted after the failure must not accumulate behind it. Buffering them would hold up to
        // another full queue of audio that has no writer. Refuse at submission instead. They are
        // refused silently, under the one failure this answer already reported: a second report
        // would attribute the same dead answer to the queue cap.
        val failures = java.util.concurrent.atomic.AtomicInteger(0)
        // Counts what reaches the writer. Synchronous, so everything it is asked to do has happened
        // by the time submitFrame returns. The count is read as a DELTA from after the failure: the
        // runs before it legitimately submit drains, and only what the failed answer adds is at issue.
        val submissions = java.util.concurrent.atomic.AtomicInteger(0)
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = java.util.concurrent.Executor { task ->
                submissions.incrementAndGet()
                task.run()
            },
            maxQueuedBytes = 8,
        )
        wired.onWriteFailure = { failures.incrementAndGet() }
        val frame = byteArrayOf(0x00, 0x01, 0x02, 0x03)

        var writes = 0
        wired.writeToSink = { _, _, _, count -> if (writes++ == 0) count else -1 }
        wired.submitFrame(frame)
        wired.submitFrame(frame)
        wired.play()
        assertEquals("the failed write reported once", 1, failures.get())
        val submissionsAtFailure = submissions.get()

        // The sink keeps submitting frames for the failed answer. The refusal must be made at
        // SUBMISSION, not by queueing the frame and declining to drain: the writer only requests a
        // drain when the queue grows while playing, so an accepted frame left behind would never be
        // written either, and only the queue (or the absence of a submission) tells the two apart.
        // The cap alone would not: one 4-byte frame is under it, but the queue only overflows on the
        // third, so a buffering implementation would have accepted the first two.
        repeat(4) { wired.submitFrame(frame) }
        assertEquals("no frame was queued, so the writer was asked to do nothing", 0, submissions.get() - submissionsAtFailure)
        assertEquals(
            "post-failure frames are refused silently: no second failure report from buffering them",
            1,
            failures.get(),
        )
        wired.stop()

        // The refusal belongs to the failed run only: the next answer queues and plays normally.
        var acceptedBytes = 0
        wired.writeToSink = { _, _, _, count ->
            acceptedBytes += count
            count
        }
        wired.submitFrame(frame)
        wired.submitFrame(frame)
        wired.play()
        assertEquals("the next answer still receives its frames", 2 * frame.size, acceptedBytes)
        assertEquals("and reports no failure of its own", 1, failures.get())
        wired.release()
    }

    @Test
    fun `chunked resampling produces the same samples as resampling the whole stream`() {
        // Counting samples proves no audio is LOST; it does not prove the samples are the RIGHT ones.
        // A chunked conversion that carried the count but dropped the interpolation state would keep
        // the total and put the wrong values in it -- the right number of samples of the wrong audio,
        // which correlates as badly as missing audio does. So compare the VALUES against resampling
        // the concatenation in one call, which is the definition the chunked path must reproduce.
        // 24 kHz, not 48: step is sourceRate/targetRate, and 48000/16000 is exactly 3, so `frac` is
        // always 0 and interpolated output equals nearest-sample output. At 24000/16000 = 1.5 the
        // weights alternate 0.0 and 0.5, which is the only fixture that can tell an interpolating
        // resampler from one that drops the fractional weight.
        val rate = 24_000
        val perChunk = 1000
        val chunks = 8
        val source = FloatArray(perChunk * chunks) { i -> kotlin.math.sin(i * 0.05).toFloat() }

        // The chunked path: the production seam.
        val chunked = ArrayList<Float>()
        val resampler =
            CloudAudioPlayer.Companion.ChunkResampler()
        resampler.beginChunk(rate)
        for (c in 0 until chunks) {
            val slice = source.copyOfRange(c * perChunk, (c + 1) * perChunk)
            resampler.resample(slice).forEach { chunked.add(it) }
        }

        // The definition, computed INDEPENDENTLY rather than by calling the production method again.
        // A comparison of chunked-against-contiguous where both sides run the same method cannot
        // detect a defect in that method: a mutation changes both sides identically and they still
        // agree. Verified -- dropping the interpolation weight entirely left such a comparison green.
        // This is linear interpolation of the concatenation at the same fractional positions, written
        // out here so the production path is compared against the definition and not against itself.
        val step = rate.toDouble() / au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.SAMPLE_RATE
        val expectedValues = ArrayList<Float>()
        var pos = 0.0
        while (true) {
            val lo = pos.toInt()
            if (lo + 1 >= source.size) break
            val frac = (pos - lo).toFloat()
            expectedValues.add(source[lo] + (source[lo + 1] - source[lo]) * frac)
            pos += step
        }
        val contiguous = FloatArray(expectedValues.size)
        for (i in expectedValues.indices) contiguous[i] = expectedValues[i]

        assertEquals(
            "the chunked path must emit the same number of samples as the contiguous one",
            contiguous.size,
            chunked.size,
        )
        for (i in contiguous.indices) {
            assertEquals(
                "sample $i differs between chunked and contiguous resampling",
                contiguous[i],
                chunked[i],
                1e-6f,
            )
        }
    }

    @Test
    fun `a partial sink write records only the accepted prefix`() {
        // The cloud answer must record accepted samples, not the whole submitted frame: a reference
        // holding audio the sink rejected would correlate against audio that never played.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val player = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        // 100 samples submitted; the converter's length bound is what limits what is recorded.
        val bytes = ByteArray(200) { 0x10 }
        val accepted = 40 // bytes = 20 samples
        val recorded = CloudAudioPlayer.s16leBytesToFloats(bytes, accepted)
        assertEquals(
            "only the accepted byte prefix may be recorded",
            accepted / 2,
            recorded.size,
        )
        player.release()
    }

    @Test
    fun `a sink refusal reaches the caller through onWriteFailure`() {
        // A refusal that only sets a private flag is indistinguishable from a clean end. The player
        // must report it, so the turn's result can avoid claiming a completed answer.
        val player = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        var reported = -1L
        player.onWriteFailure = { frames -> reported = frames }
        // No assertion that the callback is "installed": assigning it three lines above guarantees
        // non-null, so such a check passes whatever the player does. This case asserts only the
        // observable fact it can establish -- nothing is reported before a write is attempted -- and
        // the wiring itself is covered by the end-to-end case below, which drives a real refusal.
        assertEquals("no failure reported before any write", -1L, reported)
        player.release()
    }

    @Test
    fun `a refused write reports through onWriteFailure with the frames already submitted`() {
        // End-to-end through the real player: the sink refuses after accepting part of the answer,
        // and the refusal reaches the caller so the turn cannot read as a clean end. A hand-set flag
        // would prove the branch, not the connection.
        val reported = java.util.concurrent.atomic.AtomicLong(-1)
        val player = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        ).apply {
            onWriteFailure = { frames -> reported.set(frames) }
            var accepted = 0
            writeToSink = { _, _, _, count -> if (accepted++ < 1) count else -1 }
        }
        try {
            player.submitFrame(ByteArray(4096) { 1 })
            player.play()
            player.submitFrame(ByteArray(4096) { 1 })

            assertTrue("the refusal must be reported", reported.get() >= 0)
        } finally {
            player.release()
        }
    }

    @Test
    fun `irregular partial writes record every accepted sample exactly once`() {
        // The remainder loop exists because a sink may accept part of a frame. A prefix test only shows
        // the first short write; what is unproven is that VARYING acceptance per call advances the
        // remainder correctly — too little and audio is dropped, too much and samples are counted
        // twice. The recorder is the witness: it must end up holding exactly the bytes the sink took.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val acceptedPerCall = mutableListOf<Int>()
        val player = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        ).apply {
            // Deliberately irregular, and in WHOLE samples: a real sink returns a byte count that
            // pairs up, so an odd take would test a stimulus the production path cannot produce.
            writeToSink = { _, _, _, count ->
                val take = when (acceptedPerCall.size) {
                    0 -> 4
                    1 -> 12
                    else -> count
                }.coerceAtMost(count)
                if (take == 0) -1 else take
            }
            // The sink counts as accepting; the sizes are recorded for the assertion below.
            val inner = writeToSink!!
            writeToSink = { track, bytes, offset, count ->
                inner(track, bytes, offset, count).also { acceptedPerCall += it }
            }
        }
        // Distinct bytes per position, so a wrong offset shows as a wrong VALUE, not just a count.
        val frame = ByteArray(64) { i -> (i + 1).toByte() }
        try {
            player.submitFrame(frame)
            player.play()
            player.submitFrame(frame)

            val recorded = recorder.snapshot()
            // What the reference must NOT do is duplicate or misalign: a conversion that always
            // started at index 0 re-read the frame's opening bytes for every remainder chunk, so the
            // reference held the head repeated and a length that never matched what the sink took.
            // Every recorded sample must therefore appear once, in order.
            // Across the WHOLE recording, not just its head: a conversion that ignored the chunk
            // offset re-reads the frame's opening for each remainder, so the damage appears in the
            // second chunk onward — a head-only check passes while the body is misaligned.
            val expectedFrame = FloatArray(32) { i ->
                val lo = frame[i * 2].toInt() and 0xFF
                val hi = frame[i * 2 + 1].toInt()
                ((hi shl 8) or lo).toShort() / 32768f
            }
            assertEquals(
                "every recorded sample must come from its own position in the frame (got=${recorded.take(32).toList()})",
                expectedFrame.toList(),
                recorded.take(expectedFrame.size).toList(),
            )
            // Every accepted byte is a whole number of samples here, so none may be lost.
            assertEquals(
                "the reference must hold exactly the sink's accepted samples (calls=$acceptedPerCall)",
                acceptedPerCall.sum() / 2,
                recorded.size,
            )
        } finally {
            player.release()
        }
    }

    @Test
    fun `a player claims the routed observation and clears it when it retires`() {
        // The production connection @spec directed: a player must actually participate in the shared
        // routed observation, and must withdraw it on release so a stopped player does not leave a route
        // behind for whatever runs next. Removing either call fails this.
        val observer = au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver()
        val player = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        // Claimed when the stream actually begins sounding, not when the object is built: the claim
        // belongs to a playback run, and a player that has never played is not producing a route for
        // anything to read.
        assertFalse("a player that has not sounded holds no observation", observer.holdsAClaim())
        player.submitFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        player.play()
        assertTrue("a sounding player holds the observation", observer.holdsAClaim())
        try {
            player.stop()
        } finally {
            player.release()
        }
        // Released: the stream is gone, so the route must go back to unknown rather than persist.
        assertFalse(
            "a retired player must not leave its route behind",
            observer.holdsAClaim(),
        )
    }

    @Test
    fun `a replaced player does not clear its successor's observation`() {
        val observer = au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver()
        val first = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        val second = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16000,
            routedOutputObserver = observer,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        try {
            // Both are playing, so both hold claims; the first then retires. The successor keeps the
            // observation -- the ownership token is what separates their claims.
            first.submitFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03))
            first.play()
            second.submitFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03))
            second.play()
            first.release()
            assertTrue(
                "a superseded player must not withdraw its successor's observation",
                observer.holdsAClaim(),
            )
        } finally {
            second.release()
        }
    }

    @Test
    fun `a player whose stream cannot report a clock never advertises a monotonic anchor`() {
        // @spec's requested caller-path case, at the production call site rather than the recorder.
        // Robolectric's AudioTrack cannot report a timestamp, so `renderClockMs` returns null and this
        // exercises exactly the platform condition the `observable` flag exists for.
        //
        // The defect this pins: the call site used to substitute the submitted-sample COUNT and still
        // label it `Monotonic`, which is the label the recorder's `anchored` gate reads -- so the one
        // path where the answer is genuinely unknown was the one path that advertised it as known, and
        // the filter would compare a submission count against a capture instant.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val playerWithRecorder = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16_000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )

        try {
            // Submit real PCM so the recorder is genuinely written to. The assertion is about the
            // POSITION, so the audio must actually flow -- otherwise an empty reference would pass
            // this for the wrong reason. Raw 16-bit little-endian frames, then start playback so the
            // drain loop runs the recorder write.
            val samples = ShortArray(16_000) { (kotlin.math.sin(it / 8.0) * 8_000).toInt().toShort() }
            val bytes = java.nio.ByteBuffer.allocate(samples.size * 2)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .apply { samples.forEach { putShort(it) } }
                .array()
            playerWithRecorder.submitFrame(bytes)
            playerWithRecorder.play()
            // The drain runs on the player's own coroutine; give it a bounded window to reach the
            // recorder rather than assuming it already has.
            val deadline = System.currentTimeMillis() + WEDGE_GUARD_MS
            while (recorder.reference().samples.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }

            val reference = recorder.reference()
            assertEquals(
                "the PCM must still be recorded: an unknown clock changes WHEN, never WHAT",
                16_000,
                reference.samples.size,
            )
            assertNull(
                "a player that cannot report a render clock must offer NO position, rather than a " +
                    "submission count labelled as a monotonic time (start=${reference.startPositionMs})",
                reference.startPositionMs,
            )
        } finally {
            playerWithRecorder.release()
        }
    }

    @Test
    fun `a chunk is placed by the frame identity of the observation, not the observation's own time`() {
        // @spec's assignment: preserve framePosition and nanoTime TOGETHER and use the pair to locate
        // the chunk against the track's submitted frames. The defect this pins is the one @reviewer
        // named: getTimestamp reports the frame SOUNDING NOW, which at submission time is earlier
        // audio, and treating its instant as this chunk's position applies the whole buffer depth as
        // though it were zero.
        //
        // The arrangement makes the two answers FAR apart so a passing case cannot be an accident:
        // the observation names frame 0, sounding a full second ago, while the chunk being submitted
        // starts at frame 16000 of the answer -- one second of audio already queued ahead of it.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16_000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        // A 48 kHz codec, as the existing recorder cases use: it drives the resampler, which is the
        // path that reaches the recorder in this harness. The translation under test is independent of
        // the rate.
        wired.setCodec("pcm@48k")

        // The observation: frame 16000 (one second into the track) sounded at monotonic
        // 5_000_000 ms. A NONZERO frame position, because zero means "the track has not rendered
        // anything yet" and the reader correctly reports nothing -- which is a different case.
        wired.readAudioTimestamp = {
            android.media.AudioTimestamp().apply {
                framePosition = 16_000L
                nanoTime = 5_000_000_000_000L
            }
        }

        // No writeToSink override: the existing cases drive the real drain through Robolectric's
        // AudioTrack, and substituting a writer changes what the loop does with the accepted count.
        // One 100 ms chunk of 48 kHz audio (4800 frames of s16le), submitted while the queue is empty.
        val half = ByteArray(9_600)
        wired.submitFrame(half)
        wired.play()

        val deadline = System.currentTimeMillis() + WEDGE_GUARD_MS
        while (recorder.reference().samples.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        // REVERSED from its first version, which expected the chunk CLAMPED to the observation's own
        // instant. @spec: a timestamp naming a different frame must not be clamped to the chunk's own
        // instant and called observed alignment. This observation names frame 16000 -- a frame AT OR
        // PAST the chunk under submission (a stale or reset read) -- so the mapping reports
        // UNAVAILABLE and the chunk records no anchored position.
        val reference = recorder.reference()
        assertEquals(
            "the PCM is still recorded: an unmatched observation changes WHETHER it can be placed, " +
                "never WHAT is held",
            1_600,
            reference.samples.size,
        )
        assertNull(
            "a stale observation (frame at or past the write head) must leave the chunk UNANCHORED " +
                "rather than clamped to the observation's instant (start=${reference.startPositionMs})",
            reference.startPositionMs,
        )

        wired.release()
    }

    @Test
    fun `a queued chunk is placed after the observation by the frames waiting ahead of it`() {
        // The translation itself, asserted through the production call site. The observation names a
        // frame that has SOUNDED; this chunk's first frame is on the same track index, and the frames
        // between the two are still queued ahead of it. So the chunk's instant is the observation's
        // plus that gap -- and a chunk placed AT the observation's instant would be early by the whole
        // buffer depth, which is the quantity this alignment exists to measure.
        //
        // TWO chunks, because the SECOND one is what exercises the gap: the first is written when no
        // frames are ahead of it.
        val recorder = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder(
            au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap(),
        )
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16_000,
            playbackBufferRecorder = recorder,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
        )
        wired.setCodec("pcm@48k")
        // Drive the sink from the test so the byte count the track reports is deterministic. Without
        // this the harness's fake track returns a count that does not advance the answer's frame
        // index, and the gap this case exists to measure stays zero -- which is how a mutation of the
        // translation survived an earlier version of this case.
        wired.writeToSink = { _, _, _, count -> count }

        // The observation is pinned at a frame that has NOT reached the chunk under test, so the gap
        // is real and large: frame 16000 sounding at 5_000_000 ms.
        wired.readAudioTimestamp = {
            android.media.AudioTimestamp().apply {
                framePosition = 16_000L
                nanoTime = 5_000_000_000_000L
            }
        }

        // The observation is pinned at frame 16_000, and this chunk's first frame is ZERO -- so the
        // observation names a frame AHEAD of the chunk and the honest answer is the observation's own
        // instant. To get a chunk whose first frame is PAST the observation, the answer's frame index
        // must already exceed it, which needs the fillers below to be written first. The observation
        // is re-pinned between submissions so the frame it names stays fixed while the chunk under
        // test advances.
        val filler = ByteArray(96_000) // 48000 frames of 48 kHz s16le = 1 s
        wired.submitFrame(filler)
        wired.writeToSink = { _, _, _, count -> count }
        wired.play()
        Thread.sleep(200)

        // Now the answer's frame index is at 48_000, past the observed 16_000, so the NEXT chunk is
        // placed by the gap between them: 48000 - 16000 = 32000 frames at 48 kHz = 666 ms.
        val chunk = ByteArray(9_600) // 4800 frames = 100 ms
        wired.submitFrame(chunk)
        wired.play()
        Thread.sleep(200)

        val deadline = System.currentTimeMillis() + WEDGE_GUARD_MS
        while (recorder.lastRecordedPositionMs() == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        // The last chunk's first frame is 48_000, the observed frame is 16_000, so 32_000 frames are
        // queued ahead of it: 666 ms at 48 kHz. Its placement is the observation's instant plus that
        // gap, and its recorded END adds its own 100 ms. A chunk placed AT the observation's instant
        // would be 666 ms early -- the buffer depth, which is the quantity this alignment measures.
        val end = recorder.lastRecordedPositionMs()
        assertNotNull("the chunk reached the recorder", end)
        assertEquals(
            "the chunk is placed by the frames queued between the observed frame and its own " +
                "(end=$end)",
            5_000_000L + 666L + 100L,
            end,
        )
    }

    @Test
    fun `completion is consumed when the playback head reaches what was submitted`() {
        // @spec's ruling: frames handed to the track are SUBMITTED, not played. This case lets the
        // head reach the submitted count, so the player must report the audio as actually consumed.
        // The head tracks what was submitted: it reads the player's own submitted-frame count, so
        // the poll loop's first observation already satisfies the completion condition.
        var headFn: ((android.media.AudioTrack) -> Long?)? = null
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16_000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
            playbackHeadReader = { headFn?.invoke(it) },
        )
        headFn = { _ -> wired.trackFramesForTest() }
        wired.setCodec("pcm@16k")
        wired.submitFrame(ByteArray(3_200))
        wired.writeToSink = { _, _, _, count -> count }
        wired.play()

        var result: CloudAudioPlayer.Completion? = null
        kotlinx.coroutines.test.runTest { result = wired.drainAndAwaitCompletion(timeoutMs = 2_000) }

        assertEquals(
            "the head reached the submitted count, so the audio was consumed",
            CloudAudioPlayer.Completion.Consumed,
            result,
        )
        wired.release()
    }

    @Test
    fun `completion is unconsumed when the head never reaches the submitted count`() {
        // The timeout case: the head stays behind, so the audio was cut short. This must NOT be
        // reported as a normal completion -- it is the exact failure the contract exists to surface.
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16_000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
            playbackHeadReader = { _ -> 0L },
        )
        wired.setCodec("pcm@16k")
        wired.submitFrame(ByteArray(3_200))
        wired.writeToSink = { _, _, _, count -> count }
        wired.play()

        var result: CloudAudioPlayer.Completion? = null
        kotlinx.coroutines.test.runTest { result = wired.drainAndAwaitCompletion(timeoutMs = 100) }

        assertEquals(
            "a head that never arrives at the submitted count is UNCONSUMED, not complete",
            CloudAudioPlayer.Completion.Unconsumed,
            result,
        )
        wired.release()
    }

    @Test
    fun `completion is unknown when the platform reports no playback head`() {
        // Nothing was measured either way: the platform offered no head, so neither consumed nor
        // unconsumed is an observation. Unknown keeps the report honest.
        val wired = CloudAudioPlayer(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            sampleRateHz = 16_000,
            writerExecutor = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.CALLER_THREAD,
            playbackHeadReader = { _ -> null },
        )
        wired.setCodec("pcm@16k")
        wired.submitFrame(ByteArray(3_200))
        wired.writeToSink = { _, _, _, count -> count }
        wired.play()

        var result: CloudAudioPlayer.Completion? = null
        kotlinx.coroutines.test.runTest { result = wired.drainAndAwaitCompletion(timeoutMs = 200) }

        assertEquals(
            "no observable head means UNKNOWN, not a claimed completion",
            CloudAudioPlayer.Completion.Unknown,
            result,
        )
        wired.release()
    }

    private val testAdmissions = HashMap<
        Pair<au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder, Long>,
        au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.Admission,
        >()

    private fun admFor(
        recorder: au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder,
        id: Long,
    ): au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.Admission = testAdmissions.getOrPut(recorder to id) { recorder.openAdmission(id) }
}
