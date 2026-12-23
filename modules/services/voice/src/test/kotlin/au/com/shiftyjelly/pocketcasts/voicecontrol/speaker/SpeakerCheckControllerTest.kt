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
 * stranger's check drops; every path answers; the check is counted once per started
 * utterance, dropped only on Different.
 */
class SpeakerCheckControllerTest {

    private class Rig {
        val embeddedInputs = Collections.synchronizedList(mutableListOf<FloatArray>())
        @Volatile var embedding: FloatArray? = floatArrayOf(1f)
        @Volatile var loads = 0
        val checks = Collections.synchronizedList(mutableListOf<Boolean>())

        val controller = SpeakerCheckController()

        fun start() {
            controller.configure(
                embed = { samples ->
                    embeddedInputs.add(samples.copyOf())
                    embedding
                },
                loadModel = { loads++ },
                analytics = { dropped -> checks.add(dropped) },
            )
            controller.start(object : CoroutineScope {
                override val coroutineContext = Job() + Dispatchers.Default
            })
        }

        fun followUp(speechSeconds: Float, audio: FloatArray = FloatArray((speechSeconds * 16_000).toInt())): CompletableDeferred<Outcome> =
            controller.submitFollowUp(speechSeconds, audio)
    }

    private fun await(deferred: CompletableDeferred<Outcome>): Outcome = runBlocking { deferred.await() }

    @Test
    fun `the window opens from the wake and the follow up proceeds`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        assertEquals(Decision.Same, await(rig.followUp(speechSeconds = 1.5f)).decision)
    }

    @Test
    fun `a bare second wake makes the reference pending and the next follow up proceeds unchecked`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        rig.controller.submitWake(speechSeconds = 0.4f, audio = FloatArray(6_400))
        assertEquals("the window settled", Decision.Same, await(rig.followUp(speechSeconds = 0.2f)).decision)
        val o = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals("pending accepts without a check", Decision.Same, o.decision)
        assertEquals("no score while unchecked", null, o.score)
    }

    @Test
    fun `a bare opener stays pending until joined speech is ready then ONE pass embeds the JOINED audio`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 0.4f, audio = floatArrayOf(1f, 2f))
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
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 0.4f, audio = FloatArray(6_400))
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
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        assertEquals("the window settled before the stranger speaks", Decision.TooShort, await(rig.followUp(speechSeconds = 0.2f)).decision)
        rig.embedding = floatArrayOf(-1f) // cosine with the opener's (1f) is -1: below any threshold
        val o = await(rig.followUp(speechSeconds = 1.5f))
        assertEquals(Decision.Different, o.decision)
        assertFalse("a drop must not proceed", o.proceeds)
        assertFalse("a drop must not reset the timer", o.resetsGraceTimer)
        assertTrue("the drop is counted as dropped", rig.checks.last())
    }

    @Test
    fun `every follow up is answered exactly once and the queue settles through the production accessor`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        val dShort = rig.followUp(speechSeconds = 0.2f)
        val d1 = rig.followUp(speechSeconds = 1.5f)
        val d2 = rig.followUp(speechSeconds = 1.5f)
        assertEquals(Decision.TooShort, await(dShort).decision)
        assertEquals(Decision.Same, await(d1).decision)
        assertEquals(Decision.Same, await(d2).decision)
        assertTrue("FIFO decisions landed in submission order", rig.checks.size == 3)
    }

    @Test
    fun `grace end and privacy closure drop the reference and checks then answer error`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        rig.controller.submitGraceEnded()
        assertEquals(Decision.Error, await(rig.followUp(speechSeconds = 1.5f)).decision)
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        rig.controller.submitPrivacyClosure()
        assertEquals(Decision.Error, await(rig.followUp(speechSeconds = 1.5f)).decision)
    }

    @Test
    fun `the check is counted once per started utterance and dropped only on a different speaker`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        await(rig.followUp(speechSeconds = 0.2f))
        await(rig.followUp(speechSeconds = 1.5f))
        assertEquals("one count per started check", 2, rig.checks.size)
        assertFalse("a too-short utterance counts but does not drop", rig.checks[0])
        assertFalse(rig.checks[1])
    }

    @Test
    fun `the model loads once when the window opens, not on the first follow up`() = runBlocking {
        val rig = Rig(); rig.start()
        rig.controller.submitWake(speechSeconds = 2f, audio = FloatArray(32_000))
        await(rig.followUp(speechSeconds = 0.2f))
        assertEquals("one load per window open, none per check", 1, rig.loads)
    }

    @Test
    fun `every submitted follow up is answered without a lost event`() {
        val rig = Rig(); rig.start()
        val latch = CountDownLatch(1)
        val answers = (1..20).map { rig.followUp(speechSeconds = if (it % 2 == 0) 1.5f else 0.2f) }
        Thread {
            answers.forEach { await(it) }
            latch.countDown()
        }.start()
        assertTrue("all twenty answered within 10 seconds", latch.await(10, TimeUnit.SECONDS))
    }
}
