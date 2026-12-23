package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.VoiceAsrEngine
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackIntentExecutor
import au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupPracticeHandoffRelay
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull

/**
 * Step 4's practice takes its three commands before the person's player: a command the practice
 * accepted never reaches the executor, and one it did not accept goes through as usual.
 */
class SetupPracticeHandoffDispatchTest {

    private fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun engine() = Mockito.mock(VoiceAsrEngine::class.java)

    private fun token() = VoiceAsrEngine.InvocationToken(id = 1L, captureId = UUID.randomUUID())

    private fun executor(): VoicePlaybackIntentExecutor = org.mockito.kotlin.mock {
        on { runBlocking { execute(any(), any(), any(), anyOrNull()) } }.thenReturn(VoiceResponse.Silent)
    }

    private fun dispatch(relay: SetupPracticeHandoffRelay, executor: VoicePlaybackIntentExecutor, intent: VoiceIntent) = runBlocking {
        VoiceIntentDispatcher(relay).dispatch(
            scope = scope(),
            engine = engine(),
            executor = executor,
            render = { _, _ -> },
            onCommandRecognized = { },
            intent = intent,
            invocationToken = token(),
        )?.join()
        Unit
    }

    @Test
    fun `a practice command the step took never reaches the executor`() {
        val relay = SetupPracticeHandoffRelay()
        val taken = mutableListOf<SetupPracticeCommand>()
        relay.install { command ->
            taken += command
            command == SetupPracticeCommand.Pause
        }
        val executor = executor()

        dispatch(relay, executor, VoiceIntent.Playback.Pause)

        assertEquals(listOf(SetupPracticeCommand.Pause), taken)
        runBlocking { Mockito.verify(executor, Mockito.never()).execute(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `a command the step is not waiting for goes through to the executor`() {
        val relay = SetupPracticeHandoffRelay()
        relay.install { false }
        val executor = executor()

        dispatch(relay, executor, VoiceIntent.Playback.Pause)

        runBlocking { Mockito.verify(executor).execute(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `with no practice step up the command goes through to the executor`() {
        val executor = executor()

        dispatch(SetupPracticeHandoffRelay(), executor, VoiceIntent.Playback.Resume)

        runBlocking { Mockito.verify(executor).execute(any(), any(), any(), anyOrNull()) }
    }
}
