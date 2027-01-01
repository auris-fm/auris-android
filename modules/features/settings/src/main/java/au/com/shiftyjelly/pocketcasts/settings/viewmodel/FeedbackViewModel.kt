package au.com.shiftyjelly.pocketcasts.settings.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSendResult
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSender
import au.com.shiftyjelly.pocketcasts.repositories.di.IoDispatcher
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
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
 * Send stays disabled until the message has text, and always when the build has no Sentry DSN
 * (local builds): there is nowhere to send the report, and the form says so. An accepted
 * report ends in [State.sent] (the SDK queues and retries while offline, so the form says it
 * will be sent); a refusal keeps the message and ends in [State.failed], and the user can send
 * again. The draft lives in [SavedStateHandle], so a process death while typing does not lose
 * what the user wrote.
 */
@HiltViewModel
class FeedbackViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val feedbackSender: FeedbackSender,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @Named("sentryDsn") private val sentryDsn: String,
) : ViewModel() {
    private val mutableState = MutableStateFlow(State(message = savedStateHandle[KEY_DRAFT] ?: "", unavailable = sentryDsn.isBlank()))
    val state: StateFlow<State> = mutableState.asStateFlow()

    fun onMessageChange(message: String) {
        savedStateHandle[KEY_DRAFT] = message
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
            if (result == FeedbackSendResult.ACCEPTED) {
                savedStateHandle.remove<String>(KEY_DRAFT)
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
        val unavailable: Boolean = false,
    ) {
        val canSend: Boolean get() = message.isNotBlank() && !isSending && !sent && !unavailable
        val isEditable: Boolean get() = !isSending && !sent && !unavailable
    }

    private companion object {
        const val TAG = "Feedback"
        const val KEY_DRAFT = "feedback_draft"
    }
}
