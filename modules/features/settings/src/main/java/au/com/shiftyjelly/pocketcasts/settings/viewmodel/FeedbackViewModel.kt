package au.com.shiftyjelly.pocketcasts.settings.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSendResult
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSender
import au.com.shiftyjelly.pocketcasts.repositories.di.IoDispatcher
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The feedback form's state (feedback-and-error-triage.md, What the apps send).
 *
 * Send stays disabled until the message has text. An accepted report ends in [State.sent] (the
 * SDK queues and retries while offline, so the form says it will be sent); a refusal keeps the
 * message and ends in [State.failed], and the user can send again.
 */
@HiltViewModel
class FeedbackViewModel @Inject constructor(
    private val feedbackSender: FeedbackSender,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    fun onMessageChange(message: String) {
        mutableState.update { it.copy(message = message, failed = false) }
    }

    fun send() {
        val message = mutableState.value.message
        if (!mutableState.value.canSend) return
        mutableState.update { it.copy(isSending = true, failed = false) }
        viewModelScope.launch {
            val result = try {
                withContext(ioDispatcher) { feedbackSender.send(message) }
            } catch (e: Exception) {
                LogBuffer.e(TAG, e, "Feedback report failed before reaching the SDK")
                FeedbackSendResult.REFUSED
            }
            mutableState.update {
                when (result) {
                    FeedbackSendResult.ACCEPTED -> it.copy(isSending = false, sent = true)
                    FeedbackSendResult.REFUSED -> it.copy(isSending = false, failed = true)
                }
            }
        }
    }

    data class State(
        val message: String = "",
        val isSending: Boolean = false,
        val sent: Boolean = false,
        val failed: Boolean = false,
    ) {
        val canSend: Boolean get() = message.isNotBlank() && !isSending && !sent
        val isEditable: Boolean get() = !isSending && !sent
    }

    private companion object {
        const val TAG = "Feedback"
    }
}
