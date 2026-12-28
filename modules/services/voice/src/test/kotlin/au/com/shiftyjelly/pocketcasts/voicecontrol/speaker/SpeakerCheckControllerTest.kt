package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller contract: one ordered FIFO, one consumer, submission order = decision
 * order; a bare opener's reference freezes on ONE embedding over the JOINED audio; a
 * stranger's check drops; every path answers. Collaborators arrive on the constructor —
 * there is no configure step — so an instance built the way DI builds it can never run
 * an unconfigured path (the first wake loads the model and embeds, or embeds nothing).
 */
class SpeakerCheckControllerTest {

    private class Rig(
        initialEmbedding: FloatArray? = floatArrayOf(1f),
    ) {
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val drops = java.util.concurrent.atomic.AtomicInteger()
        val embeddedInputs = Collections.synchronizedList(mutableListOf<FloatArray>())

        // A DIFFERENT NAME from the constructor param: a lambda in a property initializer
        // whose simple name matches a constructor param captures the PARAM, not the
        // property, so mutations from the test thread would never be seen.
        @Volatile var embedding: FloatArray? = initialEmbedding

        @Volatile var loads = 0

        val controller = SpeakerCheckController(
            embed = { samples ->
                embeddedInputs.add(samples.copyOf())
                embedding
            },
            loadModel = { loads++ },
            analytics = object : SpeakerCheckAnalytics {
                override fun checkStarted() {
                    starts.incrementAndGet()
                }
                override fun checkDropped() {
                    drops.incrementAndGet()
                }
            },
        )

        fun start() {
            controller.start(object : CoroutineScope {
                override val coroutineContext = Job() + Dispatchers.Default
            })
        }

        fun followUp(speechSeconds: Float, audio: FloatArray = FloatArray((speechSeconds * 16_000).toInt())): CompletableDeferred<Outcome> = controller.submitFollowUp(speechSeconds, audio)
    }

    private fun await(answer: CompletableDeferred<Outcome>): Outcome = runBlocking { answer.await() }

    @Test
    fun `the window opens from the wake and the follow up proceeds`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        assertEquals(Decision.Same, await(rig.followUp(speechSeconds = 1.5f)).decision)
    }

    @Test
    fun `a bare second wake makes the reference pending and the next follow up proceeds unchecked`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 0.4f, audio = FloatArray(6_400))
        assertEquals("the window settled", Decision.Same, await(rig.followUp(speechSeconds = 0.2f)).decision)
        val o = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals("pending accepts without a check", Decision.Same, o.decision)
        assertEquals("no score while unchecked", null, o.score)
        assertEquals("a pending join is not a started check", 0, rig.starts.get())
    }

    @Test
    fun `a bare opener stays pending until joined speech is ready then ONE pass embeds the JOINED audio`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 0.4f, audio = floatArrayOf(1f, 2f))
        assertEquals("still short: proceeds unchecked", Decision.Same, await(rig.followUp(speechSeconds = 0.5f, audio = floatArrayOf(3f))).decision)
        assertEquals("no embedding pass ran yet, only the opener's", 1, rig.embeddedInputs.size)
        rig.embedding = floatArrayOf(9f, 9f, 9f, 9f, 9f) // what the joined pass will return
        assertEquals(
            "the completing utterance also proceeds unchecked",
            Decision.Same,
            await(rig.followUp(speechSeconds = 0.4f, audio = floatArrayOf(4f, 5f))).decision,
        )
        assertEquals(
            "the pass ran over the opener's and both follow-ups' audio together",
            listOf(1f, 2f, 3f, 4f, 5f),
            rig.embeddedInputs.last().toList(),
        )
        rig.embedding = floatArrayOf(1f) // 1-dim vs the 5-dim joined reference: score null -> Error proceeds
        assertEquals(
            Decision.Error,
            await(rig.followUp(speechSeconds = 1.5f)).decision,
        )
    }

    @Test
    fun `a stranger following a bare opener never becomes the reference`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 0.4f, audio = FloatArray(6_400))
        assertEquals(
            "the completing stranger proceeds unchecked",
            Decision.Same,
            await(rig.followUp(speechSeconds = 1.5f, audio = FloatArray(24_000))).decision,
        )
        rig.embedding = null
        assertEquals(
            "the failed joined pass leaves NO reference: error, proceed",
            Decision.Error,
            await(rig.followUp(speechSeconds = 1.5f)).decision,
        )
    }

    @Test
    fun `a different speaker is dropped before routing and is the only non reset`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        assertEquals("the window settled before the stranger speaks", Decision.TooShort, await(rig.followUp(speechSeconds = 0.2f)).decision)
        assertEquals("too short is not a started check", 0, rig.starts.get())
        rig.embedding = floatArrayOf(-1f) // cosine with the opener's (1f) is -1: below any threshold
        val o = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals(Decision.Different, o.decision)
        assertEquals("a checked utterance counts", 1, rig.starts.get())
        assertFalse("a drop must not proceed", o.proceeds)
        assertFalse("a drop must not reset the timer", o.resetsGraceTimer)
    }

    @Test
    fun `every follow up is answered exactly once and the queue settles through the production accessor`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        val dShort = rig.followUp(speechSeconds = 0.2f)
        val d1 = rig.followUp(speechSeconds = 1.5f)
        val d2 = rig.followUp(speechSeconds = 1.5f)
        assertEquals(Decision.TooShort, await(dShort).decision)
        assertEquals(Decision.Same, await(d1).decision)
        assertEquals(Decision.Same, await(d2).decision)
    }

    @Test
    fun `grace end drops the reference and checks then answer error`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        // The close that ends THIS window is the next epoch (1).
        rig.controller.submitGraceEnded(closeEpoch = 1)
        assertEquals(Decision.Error, await(rig.followUp(speechSeconds = 1.5f)).decision)
    }

    @Test
    fun `the model loads once when the window opens, not on the first follow up`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        await(rig.followUp(speechSeconds = 0.2f))
        assertEquals("one load per window open, none per check", 1, rig.loads)
    }

    @Test
    fun `an embedder throw answers error and does not kill the consumer`() = runBlocking {
        var throwNext = true
        val controller = SpeakerCheckController(
            embed = { samples ->
                if (samples.size == 24_000 && throwNext) {
                    throwNext = false
                    throw IllegalStateException("model exploded")
                }
                floatArrayOf(1f)
            },
            loadModel = { },
            analytics = object : SpeakerCheckAnalytics {
                override fun checkStarted() {}
                override fun checkDropped() {}
            },
        )
        controller.start(object : CoroutineScope {
            override val coroutineContext = Job() + Dispatchers.Default
        })
        controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        val thrown = controller.submitFollowUp(speechSeconds = 1.5f, audio = FloatArray(24_000))
        val timeout = java.util.concurrent.TimeUnit.SECONDS
        val outcome = kotlinx.coroutines.withTimeout(timeout.toMillis(5)) { thrown.await() }
        assertEquals("the throw reads as an error at the gate", Decision.Error, outcome.decision)
        assertTrue("an error proceeds", outcome.proceeds)
        // The consumer is still alive: the next checked follow-up runs and answers.
        val next = controller.submitFollowUp(speechSeconds = 1.5f, audio = FloatArray(24_000))
        assertEquals(Decision.Same, kotlinx.coroutines.withTimeout(timeout.toMillis(5)) { next.await() }.decision)
    }

    @Test
    fun `every submitted follow up is answered without a lost event`() {
        val rig = Rig()
        rig.start()
        val latch = CountDownLatch(1)
        val answers = (1..20).map { rig.followUp(speechSeconds = if (it % 2 == 0) 1.5f else 0.2f) }
        Thread {
            answers.forEach { await(it) }
            latch.countDown()
        }.start()
        assertTrue("all twenty answered within 10 seconds", latch.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `a controller built the way DI builds it answers every wake and follow up without a crash`() = runBlocking {
        // DI's composition until the model slice lands: the embedder answers null, the
        // load is a no-op — every check reads Error and proceeds.
        val controller = SpeakerCheckController(
            embed = { null },
            loadModel = {},
            analytics = object : SpeakerCheckAnalytics {
                override fun checkStarted() {}
                override fun checkDropped() {}
            },
        )
        controller.start(object : CoroutineScope {
            override val coroutineContext = Job() + Dispatchers.Default
        })
        controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        val o = controller.submitFollowUp(speechSeconds = 1.5f, audio = FloatArray(24_000))
        val outcome = o.await()
        assertEquals(Decision.Error, outcome.decision)
        assertTrue("an error proceeds", outcome.proceeds)
    }

    @Test
    fun `a late close for an older epoch leaves the newer reference alone`() = runBlocking {
        val rig = Rig()
        rig.start()
        // Reference created under close epoch 1 (a close happened before this window).
        rig.controller.submitWake(closeEpoch = 1, speechSeconds = 2f, audio = FloatArray(32_000))
        // A STALE close — an event for the older close, delivered late — must be ignored.
        rig.controller.submitGraceEnded(closeEpoch = 0)
        // The BOUNDARY: the previous close bumped the counter to 1 BEFORE its hook fired,
        // so a wake processed in between is stamped 1; the late GraceEnded(1) is that same
        // close arriving late, not this window's own (this window's close is 2).
        rig.controller.submitGraceEnded(closeEpoch = 1)
        assertEquals("the equal-epoch close is stale for this reference", Decision.Same, await(rig.followUp(speechSeconds = 1.5f)).decision)
        val kept = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals("the reference survived the stale close", Decision.Same, kept.decision)
        assertEquals("both kept checked utterances count", 2, rig.starts.get())
        // The close that ends THIS reference's window is the next one.
        rig.controller.submitGraceEnded(closeEpoch = 2)
        val dropped = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals("the window's own close drops the reference", Decision.Error, dropped.decision)
        assertEquals("no reference, no check started", 2, rig.starts.get())
    }

    @Test
    fun `a successor command is not a close so the reference survives it`() = runBlocking {
        val rig = Rig()
        rig.start()
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        // A successor command advances the window generation WITHOUT a close: no
        // GraceEnded is submitted, so no epoch moves — the reference must survive.
        // The successor's own wake replaces the reference by its own rule (still frozen).
        rig.controller.submitWake(closeEpoch = 0, speechSeconds = 2f, audio = FloatArray(32_000))
        val o = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals("checked against the reference the successor did not wipe", Decision.Same, o.decision)
        assertEquals(1, rig.starts.get())
    }
}
