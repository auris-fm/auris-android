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

/**
 * Ordered-control tests for the local engine's ownership and supersession
 * rules (reviewer d245dc95 #2/#3): a newer utterance stops an in-flight
 * generation at admission, a release during native generation destroys the
 * handle only after generation left it, a cancelled caller propagates
 * cancellation, and a sink-reported short play is incomplete — never success.
 */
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
    ) : NativeOfflineTts {
        override val sampleRate = 44_100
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

    private fun engine(native: NativeOfflineTts, sink: LocalAudioSink = FakeSink()) = LocalVoiceTtsEngine(
        nativeTts = native,
        audioSink = sink,
        phraseCache = PhraseCache(),
        playbackBufferRecorder = null,
    )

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
        assertTrue("sink's stop check must observe the cancellation", stopCheckObserved)
    }
}
