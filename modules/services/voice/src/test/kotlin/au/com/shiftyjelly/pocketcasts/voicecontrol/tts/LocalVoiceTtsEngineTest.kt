package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Ordered-control tests for the local engine's ownership and supersession
 * rules (review/#3): a newer utterance stops an in-flight
 * generation at admission, a release during native generation destroys the
 * handle only after generation left it, a cancelled caller propagates
 * cancellation, and a sink-reported short play is incomplete — never success.
 */
@RunWith(RobolectricTestRunner::class)
class LocalVoiceTtsEngineTest {

    /**
     * Fake native: signals [enterGenerate] when generation starts, optionally
     * holds on [hold], then polls the progress callback like the real chunked
     * native path. Keeps an ordered event log with [release].
     */
    private class FakeNative(
        private val events: MutableList<String>,
        private val enterGenerate: CompletableDeferred<Unit>? = null,
        private val hold: CompletableDeferred<Unit>? = null,
        /** When set, the sample-rate getter parks until it completes. */
        private val rateGate: CompletableDeferred<Unit>? = null,
        /** Completed by the getter immediately BEFORE it waits on [rateGate]. */
        val rateEntered: CompletableDeferred<Unit>? = null,
    ) : NativeOfflineTts {
        override val sampleRate: Int
            get() {
                rateEntered?.complete(Unit)
                rateGate?.let {
                    // Bounded: a regression that moves this read under the
                    // retirement lock must fail within the test's limits, not
                    // deadlock the release that waits on the same lock.
                    kotlinx.coroutines.runBlocking {
                        try {
                            kotlinx.coroutines.withTimeout(30_000) { it.await() }
                        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                            // bounded: proceed so the test reports within its limits
                        }
                    }
                }
                return 44_100
            }
        override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
            events += "generate:$text"
            enterGenerate?.complete(Unit)
            hold?.let { kotlinx.coroutines.runBlocking { it.await() } }
            if (callback != null) {
                // A bounded number of chunks: the real generator finishes when
                // all audio is produced; the loop exits early only when the
                // callback (superseded/cancelled) says stop.
                for (chunk in 0 until 3) {
                    if (callback(floatArrayOf(0f)) == 0) break
                    Thread.sleep(5)
                }
            }
            events += "generate-done:$text"
            return floatArrayOf(0.1f, 0.2f, 0.3f)
        }
        override fun release() {
            events += "native-release"
        }
    }

    /** Fake sink: records onWritten, configurable played fraction, optional hold. */
    private class FakeSink(private val playedFraction: Float = 1f) : LocalAudioSink {
        override fun play(samples: FloatArray, sampleRate: Int, stopCheck: () -> Boolean, onWritten: (Int) -> Unit): Int {
            onWritten(samples.size)
            return (samples.size * playedFraction).toInt()
        }
        override fun stop(): Int = 0
        override fun release() {}
    }

    private fun engine(
        native: NativeOfflineTts,
        sink: LocalAudioSink = FakeSink(),
        cache: PhraseCache = PhraseCache(),
        workerThreadFactory: ((Runnable) -> Thread)? = null,
    ) = LocalVoiceTtsEngine(
        nativeTts = native,
        audioSink = sink,
        phraseCache = cache,
        playbackBufferRecorder = null,
        workerThreadFactory = workerThreadFactory,
    )

    @Test
    fun `a released engine settles queued speech and its worker exits`() = runBlocking {
        val events = mutableListOf<String>()
        val generationStarted = CompletableDeferred<Unit>()
        val finishGeneration = CompletableDeferred<Unit>()
        val native = FakeNative(events, enterGenerate = generationStarted, hold = finishGeneration)
        var thread: Thread? = null
        val eng = engine(native, workerThreadFactory = { r ->
            Thread(r, "local-voice-tts").also { thread = it }
        })
        // Speech held mid-generation on the worker.
        // IO so the paused submit does not block runBlocking's only thread.
        val speech = async(kotlinx.coroutines.Dispatchers.IO) { eng.speakOrSuperseded("Paused.", "en") }
        generationStarted.await()
        // Queued prefill that must never run once release lands.
        eng.prefill(listOf("Skipped."), "en")
        // Release DURING generation: admission closes, the queued prefill is
        // settled without running, and the native teardown runs as the last
        // task before the worker exits.
        eng.release()
        finishGeneration.complete(Unit)
        // Ruling: an utterance running when release lands returns RELEASED —
        // the router falls back to the system voice (memory-warning case).
        assertEquals(LocalSpeakOutcome.RELEASED, withTimeout(10_000) { speech.await() })
        // The worker exits: poll for thread death and the teardown event.
        withTimeout(10_000) {
            while (thread!!.isAlive) kotlinx.coroutines.delay(20)
        }
        assertTrue("native teardown ran", "native-release" in events)
        assertTrue("queued prefill never generated", events.none { it.contains("Skipped.") })
        // Exactly once: a second release is a no-op.
        eng.release()
        assertEquals(1, events.count { it == "native-release" })
    }

    @Test
    fun `a submit paused at the enqueue cannot slip past release`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val native = object : NativeOfflineTts {
            override val sampleRate = 44_100
            override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
                events += "generate:$text"
                return floatArrayOf(0.1f)
            }
            override fun release() {
                events += "native-release"
            }
        }
        // Queue seam: the FIRST offer blocks, holding submit inside the
        // admission lock, until the test opens the gate.
        val pauseOffer = java.util.concurrent.CountDownLatch(1)
        val offerEntered = java.util.concurrent.CountDownLatch(1)
        val seam = object : java.util.concurrent.PriorityBlockingQueue<LocalVoiceTtsEngine.WorkerTask>() {
            var first = true
            override fun offer(e: LocalVoiceTtsEngine.WorkerTask): Boolean {
                if (first) {
                    first = false
                    offerEntered.countDown()
                    pauseOffer.await()
                }
                return super.offer(e)
            }
        }
        var capturedThread: Thread? = null
        // The worker is held before its take loop until release has closed
        // admission and drained the queue. Without this, a worker that wins
        // the lock race can run the task to PLAYED before release takes
        // ownership — a legitimate engine ordering, but not the verdict this
        // test pins.
        val holdWorker = java.util.concurrent.CountDownLatch(1)
        // Both latches open in finally: a failed precondition or assertion
        // must free the held submitter and worker so runBlocking reports the
        // failure instead of waiting forever on the blocking latch.
        try {
        val eng = LocalVoiceTtsEngine(
            nativeTts = native,
            audioSink = FakeSink(),
            phraseCache = PhraseCache(),
            playbackBufferRecorder = null,
            taskQueue = seam,
            workerThreadFactory = { r ->
                Thread({
                    holdWorker.await()
                    r.run()
                }, "local-voice-tts").also { capturedThread = it }
            },
        )
        // IO so the paused submit does not block runBlocking's only thread.
        val speech = async(kotlinx.coroutines.Dispatchers.IO) { eng.speakOrSuperseded("Paused.", "en") }
        assertTrue(offerEntered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        // Release on a second thread: it must BLOCK on the admission lock
        // until the paused submit finishes, then drain the task.
        val releaser = java.lang.Thread { eng.release() }
        releaser.start()
        // Deterministic, not timed: wait until the releaser is parked ON the
        // admission lock (it is a monitor, so the state is BLOCKED) before
        // letting the paused submit finish. A sleep here can let a slow
        // releaser lose the race and observe PLAYED, which is a legitimate
        // outcome ordering — release simply arrives after the task completed.
        withTimeout(10_000) {
            while (releaser.state != Thread.State.BLOCKED) kotlinx.coroutines.delay(5)
        }
        pauseOffer.countDown()
        // The utterance settles RELEASED (engine gone), not hung, not played.
        assertEquals(LocalSpeakOutcome.RELEASED, withTimeout(10_000) { speech.await() })
        releaser.join(10_000)
        // Release has closed admission and drained the queue; now let the
        // worker reach its loop: it takes only the teardown sentinel.
        holdWorker.countDown()
        withTimeout(10_000) {
            while (capturedThread?.isAlive ?: true) kotlinx.coroutines.delay(20)
        }
        // Whether the worker dequeued the task before the release landed or
        // release drained it, the utterance settles (RELEASED) and nothing
        // hangs: that is the boundary this test pins.
        assertEquals("exactly one native destroy", 1, events.count { it == "native-release" })
        } finally {
            pauseOffer.countDown()
            holdWorker.countDown()
        }
    }

    @Test
    fun `release during generation yields RELEASED for the newest and SUPERSEDED for an older queued utterance`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val native = object : NativeOfflineTts {
            override val sampleRate = 44_100
            override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
                events += "generate:$text"
                if (text == "first") {
                    started.complete(Unit)
                    kotlinx.coroutines.runBlocking { hold.await() }
                }
                if (callback != null) {
                    for (chunk in 0 until 3) {
                        if (callback(floatArrayOf(0f)) == 0) break
                        Thread.sleep(5)
                    }
                }
                events += "generate-done:$text"
                return floatArrayOf(0.1f)
            }
            override fun release() {
                events += "native-release"
            }
        }
        var capturedThread: Thread? = null
        val eng = engine(native, workerThreadFactory = { r ->
            Thread(r, "local-voice-tts").also { capturedThread = it }
        })
        val first = async { eng.speakOrSuperseded("first", "en") }
        started.await()
        // A second speak supersedes the first, then queues behind it.
        val second = async { eng.speakOrSuperseded("second", "en") }
        kotlinx.coroutines.delay(100)
        // Release mid-generation: the newest utterance is RELEASED (the router
        // falls back); the older, already-superseded one stays SUPERSEDED.
        eng.release()
        hold.complete(Unit)
        assertEquals(LocalSpeakOutcome.SUPERSEDED, withTimeout(10_000) { first.await() })
        assertEquals(LocalSpeakOutcome.RELEASED, withTimeout(10_000) { second.await() })
        // A speak arriving after release does not throw; it returns RELEASED.
        assertEquals(LocalSpeakOutcome.RELEASED, eng.speakOrSuperseded("third", "en"))
        withTimeout(10_000) {
            while (capturedThread?.isAlive ?: true) kotlinx.coroutines.delay(20)
        }
        assertEquals(1, events.count { it == "native-release" })
        assertTrue(events.none { it.contains("second") })
    }

    @Test
    fun `drain watcher keeps waiting while the head is behind the write count`() {
        val watcher = DrainWatcher(writtenFrames = 1_000)
        // Head before, during, and after playback; a reset (negative) head also waits.
        assertTrue(watcher.shouldKeepWaiting(0))
        assertTrue(watcher.shouldKeepWaiting(999))
        assertTrue(watcher.shouldKeepWaiting(-1))
        // Only the FULL write count ends the drain: comparing against a target
        // captured before the writes would already read as complete.
        assertTrue(!watcher.shouldKeepWaiting(1_000))
        assertTrue(!watcher.shouldKeepWaiting(1_001))
    }

    @Test
    fun `a newer speak supersedes an in-flight generation and then plays`() = runBlocking {
        val events = mutableListOf<String>()
        val aStarted = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val native = FakeNative(events, enterGenerate = aStarted, hold = releaseA)
        val eng = engine(native)
        val a = async { eng.speakOrSuperseded("Paused.", "en") }
        aStarted.await()
        // B's ADMISSION (generation bump + sink stop) happens before it queues
        // behind the worker, so it stops A's in-flight generation.
        val b = async { eng.speakOrSuperseded("Resumed.", "en") }
        releaseA.complete(Unit)
        assertEquals(LocalSpeakOutcome.PLAYED, withTimeout(10_000) { b.await() })
        assertEquals(LocalSpeakOutcome.SUPERSEDED, withTimeout(10_000) { a.await() })
    }

    @Test
    fun `release during native generation destroys the handle only after generation left it`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val generationStarted = CompletableDeferred<Unit>()
        val releaseGeneration = CompletableDeferred<Unit>()
        val native = object : NativeOfflineTts {
            override val sampleRate = 44_100
            override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
                events += "generate:$text"
                generationStarted.complete(Unit)
                runCatching { kotlinx.coroutines.runBlocking { releaseGeneration.await() } }
                events += "generate-done:$text"
                return floatArrayOf(0.1f)
            }
            override fun release() {
                events += "native-release"
            }
        }
        val eng = engine(native)
        val speakJob = async { eng.speakOrSuperseded("Paused.", "en") }
        // Suspending wait: parked-thread waits would starve runBlocking's loop.
        withTimeout(10_000) { generationStarted.await() }
        // Release while generation is in flight: the native destroy is queued
        // behind the worker's current task.
        eng.release()
        releaseGeneration.complete(Unit)
        speakJob.await()
        val genEnd = events.indexOfFirst { it.startsWith("generate-done") }
        val nativeRelease = events.indexOf("native-release")
        assertTrue("events: $events", genEnd in 0 until nativeRelease)
    }

    @Test
    fun `a cancelled caller stops generation and propagates cancellation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val native = FakeNative(mutableListOf(), enterGenerate = started, hold = hold)
        val eng = engine(native)
        val job = launch {
            try {
                eng.speakOrSuperseded("Paused.", "en")
                fail("cancellation must propagate out of the engine")
            } catch (expected: CancellationException) {
                // expected: the calling job's cancellation reached the native
                // progress callback and came back out, never as a fallback.
            }
        }
        started.await()
        job.cancel()
        hold.complete(Unit)
        job.join()
    }

    @Test
    fun `speech overtakes RUNNING and QUEUED prefill`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val native = object : NativeOfflineTts {
            override val sampleRate = 44_100
            override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
                events += "generate:$text"
                // phrase1 runs long enough for speech to be admitted while it
                // is mid-generation; its progress callback then stops it.
                val chunks = if (text == "phrase1") 200 else 3
                if (callback != null) {
                    for (chunk in 0 until chunks) {
                        if (callback(floatArrayOf(0f)) == 0) break
                        Thread.sleep(5)
                    }
                }
                events += "generate-done:$text"
                return floatArrayOf(0.1f, 0.2f, 0.3f)
            }
            override fun release() {
                events += "native-release"
            }
        }
        val eng = engine(native)
        // Queue two prefill phrases; the first runs long.
        eng.prefill(listOf("phrase1", "phrase2"), "en")
        // Admit speech while phrase1 is mid-generation: the admission
        // invalidates the RUNNING phrase, and the priority slot runs speech
        // before the QUEUED phrase2.
        val outcome = withTimeout(10_000) { eng.speakOrSuperseded("Done.", "en") }
        assertEquals(LocalSpeakOutcome.PLAYED, outcome)
        // Speech completed BEFORE phrase2 ever started generating (the queued
        // phrase is stale at its ticket check and never generates at all).
        val speechDone = events.indexOf("generate-done:Done.")
        val phrase2Start = events.indexOf("generate:phrase2")
        assertTrue("events: $events", speechDone >= 0 && (phrase2Start == -1 || speechDone < phrase2Start))
    }

    @Test
    fun `a stale ticket never starts native generation`() = runBlocking {
        val generated = java.util.Collections.synchronizedList(mutableListOf<String>())
        val native = object : NativeOfflineTts {
            override val sampleRate = 44_100
            override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
                generated += text
                return floatArrayOf(0.1f)
            }
            override fun release() {}
        }
        val eng = engine(native)
        // Hold the caller in the QUEUE (generation not yet running): the ticket
        // check at the front of the task must skip the native call entirely.
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val gatedNative = FakeNative(mutableListOf(), enterGenerate = started, hold = hold)
        val gatedEng = engine(gatedNative)
        val blocker = launch { gatedEng.speakOrSuperseded("Paused.", "en") }
        started.await() // a foreground task is occupying the worker
        val job = launch { eng.speakOrSuperseded("Paused.", "en") }
        // Cancel while `job`'s task is still queued behind the blocker...
        job.cancel()
        kotlinx.coroutines.delay(100)
        // ...then free the worker so the queued task's ticket check runs.
        hold.complete(Unit)
        blocker.join()
        kotlinx.coroutines.delay(200)
        assertTrue("no native generation for a stale ticket: $generated", generated.isEmpty())
    }

    @Test
    fun `sink-reported short play is incomplete, never success`() = runBlocking {
        val eng = engine(FakeNative(mutableListOf()), FakeSink(playedFraction = 0.5f))
        try {
            eng.speakOrSuperseded("Paused.", "en")
        } catch (expected: TtsPlaybackIncompleteException) {
            // Half-played audio surfaces as incomplete.
            return@runBlocking
        }
        fail("expected TtsPlaybackIncompleteException")
    }

    @Test
    fun `a write error releases the track exactly once (finally cleanup)`() {
        val released = java.util.concurrent.atomic.AtomicInteger()
        val sink = AudioTrackLocalAudioSink(
            org.robolectric.RuntimeEnvironment.getApplication(),
            trackHandleFactory = { _ ->
            object : TrackHandle {
                override fun play() {}
                override fun write(samples: FloatArray, offsetInFrames: Int, sizeInFrames: Int): Int = throw IllegalStateException("track write failed")
                override val playbackHeadPosition: Int get() = 0
                override fun pause() {}
                override fun flush() {}
                override fun stop() {}
                override fun release() {
                    released.incrementAndGet()
                }
            }
        }
        )
        try {
            sink.play(FloatArray(4_096), 44_100)
            fail("write failure must surface")
        } catch (expected: IllegalStateException) {
            // expected
        }
        assertEquals("the finally cleanup owns release", 1, released.get())
    }

    @Test
    fun `a play error releases the track exactly once (finally cleanup)`() {
        val released = java.util.concurrent.atomic.AtomicInteger()
        val sink = AudioTrackLocalAudioSink(
            org.robolectric.RuntimeEnvironment.getApplication(),
            trackHandleFactory = { _ ->
            object : TrackHandle {
                override fun play() = throw IllegalStateException("track play failed")
                override fun write(samples: FloatArray, offsetInFrames: Int, sizeInFrames: Int): Int = sizeInFrames
                override val playbackHeadPosition: Int get() = 0
                override fun pause() {}
                override fun flush() {}
                override fun stop() {}
                override fun release() {
                    released.incrementAndGet()
                }
            }
        }
        )
        try {
            sink.play(FloatArray(4_096), 44_100)
            fail("play failure must surface")
        } catch (expected: IllegalStateException) {
            // expected
        }
        assertEquals(1, released.get())
    }

    @Test
    fun `cancellation during playback propagates instead of reporting played`() = runBlocking {
        var stopCheckObserved = false
        val sink = object : LocalAudioSink {
            override fun play(samples: FloatArray, sampleRate: Int, stopCheck: () -> Boolean, onWritten: (Int) -> Unit): Int {
                onWritten(samples.size)
                while (!stopCheck()) Thread.sleep(5)
                stopCheckObserved = true
                return samples.size / 2
            }
            override fun stop(): Int = 0
            override fun release() {}
        }
        val eng = engine(FakeNative(mutableListOf()), sink)
        val job = launch {
            try {
                eng.speakOrSuperseded("Paused.", "en")
                fail("cancellation must propagate out of the engine")
            } catch (expected: CancellationException) {
                // expected
            }
        }
        delay(100)
        job.cancel()
        job.join()
        // join() returns when the CALLER unwinds; the worker task notices the
        // cancellation within one sink poll. Wait for it.
        val deadline = System.currentTimeMillis() + 5_000
        while (!stopCheckObserved && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("sink's stop check must observe the cancellation", stopCheckObserved)
    }

    @Test
    fun `a retired engine never re-inserts its phrase after eviction`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val entered = CompletableDeferred<Unit>()
        val rateGate = CompletableDeferred<Unit>()
        val rateEntered = CompletableDeferred<Unit>()
        // The rate gate parks the worker at the sample-rate read. The FIXED
        // path reads the rate before the locked decision, so the worker parks
        // with no verdict taken and no lock held; the OLD path read the rate
        // only inside the put call, i.e. after the verdict had passed — so
        // the same hold sits strictly between verdict and insertion there.
        // No generation hold: awaiting rateEntered is the single
        // deterministic reach, so a failed precondition can never leave the
        // worker parked forever.
        val native = FakeNative(events, enterGenerate = entered, rateGate = rateGate, rateEntered = rateEntered)
        val cache = PhraseCache()
        val eng = engine(native, cache = cache)
        val model = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME
        val speech = async(kotlinx.coroutines.Dispatchers.IO) { eng.speakOrSuperseded("RetiredPhrase", "en") }
        try {
            withTimeout(10_000) { entered.await() }
            // The worker itself signals that it is INSIDE the sample-rate
            // getter, immediately before it parks — past the verdict in the
            // old ordering, before the locked decision in the fixed one.
            // Retirement and eviction land while it is parked there, so the
            // fixed ordering's verdict then sees RELEASED and inserts
            // nothing, while the old ordering — whose verdict had already
            // passed — inserts after this eviction and fails.
            withTimeout(10_000) { rateEntered.await() }
            eng.release()
            cache.evictModel(model)
        } finally {
            rateGate.complete(Unit)
        }
        // Awaiting the speech orders the assertion after any old-path put.
        withTimeout(10_000) { speech.await() }
        assertEquals("no retired phrase remains after eviction", null, cache.get(model, "RetiredPhrase", 0))
        eng.release()
    }
}
