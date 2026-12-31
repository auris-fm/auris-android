package au.com.shiftyjelly.pocketcasts.settings.viewmodel

import androidx.lifecycle.SavedStateHandle
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSendResult
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSender
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FeedbackViewModelTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private val sent = mutableListOf<String>()

    private fun viewModel(
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        result: FeedbackSendResult = FeedbackSendResult.ACCEPTED,
    ) = FeedbackViewModel(
        savedStateHandle = savedStateHandle,
        feedbackSender = object : FeedbackSender {
            override fun send(message: String): FeedbackSendResult {
                sent += message
                return result
            }
        },
        ioDispatcher = coroutineRule.testDispatcher,
    )

    @Test
    fun `send is disabled until the message has text`() {
        val viewModel = viewModel()

        assertFalse(viewModel.state.value.canSend)

        viewModel.onMessageChange("   \n ")

        assertFalse(viewModel.state.value.canSend)

        viewModel.onMessageChange("The player stops after a while")

        assertTrue(viewModel.state.value.canSend)
    }

    @Test
    fun `send hands the message to the feedback sender and ends sent`() = runTest {
        val viewModel = viewModel()

        viewModel.onMessageChange("The player stops after a while")
        viewModel.send()
        advanceUntilIdle()

        assertEquals(listOf("The player stops after a while"), sent)
        assertTrue(viewModel.state.value.sent)
        assertFalse(viewModel.state.value.isSending)
        assertFalse(viewModel.state.value.failed)
        assertFalse(viewModel.state.value.canSend)
    }

    @Test
    fun `a refused report keeps the message and says it could not be sent`() = runTest {
        val viewModel = viewModel(result = FeedbackSendResult.REFUSED)

        viewModel.onMessageChange("The player stops after a while")
        viewModel.send()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals("The player stops after a while", state.message)
        assertTrue(state.failed)
        assertFalse(state.sent)
        assertTrue(state.canSend)
    }

    @Test
    fun `editing the message after a refusal clears the refusal`() = runTest {
        val viewModel = viewModel(result = FeedbackSendResult.REFUSED)

        viewModel.onMessageChange("The player stops after a while")
        viewModel.send()
        advanceUntilIdle()
        viewModel.onMessageChange("The player stops after a while on Android 15")

        assertFalse(viewModel.state.value.failed)
    }

    @Test
    fun `send does nothing while the message is blank`() = runTest {
        val viewModel = viewModel()

        viewModel.onMessageChange("  ")
        viewModel.send()
        advanceUntilIdle()

        assertTrue(sent.isEmpty())
        assertFalse(viewModel.state.value.isSending)
        assertFalse(viewModel.state.value.sent)
        assertFalse(viewModel.state.value.failed)
    }

    @Test
    fun `the draft survives the view model being recreated after process death`() {
        val savedStateHandle = SavedStateHandle()
        val first = viewModel(savedStateHandle)
        first.onMessageChange("The player stops after a while")

        val restored = viewModel(savedStateHandle)

        assertEquals("The player stops after a while", restored.state.value.message)
        assertTrue(restored.state.value.canSend)
    }

    @Test
    fun `an accepted report clears the saved draft`() = runTest {
        val savedStateHandle = SavedStateHandle()
        val first = viewModel(savedStateHandle)
        first.onMessageChange("The player stops after a while")
        first.send()
        advanceUntilIdle()

        val restored = viewModel(savedStateHandle)

        assertEquals("", restored.state.value.message)
        assertFalse(restored.state.value.canSend)
    }

    @Test
    fun `send is busy while the report is in flight`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val viewModel = FeedbackViewModel(
            savedStateHandle = SavedStateHandle(),
            feedbackSender = object : FeedbackSender {
                override fun send(message: String): FeedbackSendResult {
                    sent += message
                    return FeedbackSendResult.ACCEPTED
                }
            },
            ioDispatcher = ioDispatcher,
        )

        viewModel.onMessageChange("The player stops after a while")
        viewModel.send()

        assertTrue(viewModel.state.value.isSending)
        assertFalse(viewModel.state.value.canSend)
        assertTrue(sent.isEmpty())

        advanceUntilIdle()

        assertFalse(viewModel.state.value.isSending)
        assertTrue(viewModel.state.value.sent)
        assertEquals(listOf("The player stops after a while"), sent)
    }

    @Test
    fun `a sender that throws is a refusal`() = runTest {
        val viewModel = FeedbackViewModel(
            savedStateHandle = SavedStateHandle(),
            feedbackSender = object : FeedbackSender {
                override fun send(message: String): FeedbackSendResult = throw IllegalStateException("unreadable log")
            },
            ioDispatcher = coroutineRule.testDispatcher,
        )

        viewModel.onMessageChange("The player stops after a while")
        viewModel.send()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals("The player stops after a while", state.message)
        assertTrue(state.failed)
        assertFalse(state.sent)
        assertTrue(state.canSend)
    }
}
