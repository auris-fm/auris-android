package au.com.shiftyjelly.pocketcasts.account.viewmodel

import androidx.annotation.StringRes
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.repositories.subscription.SubscriptionManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.CodeRequestResult
import au.com.shiftyjelly.pocketcasts.repositories.sync.LoginResult
import au.com.shiftyjelly.pocketcasts.repositories.sync.SignInSource
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * Signing in by emailed code.
 *
 * One screen, two steps (docs/specs/accounts.md#apps): the email, then the code sent to it. There is
 * no password field and no separate sign-up — an address without an account gets one on first
 * sign-in — so both steps are the same flow and share this view model.
 */
@HiltViewModel
class SignInViewModel
@Inject constructor(
    private val syncManager: SyncManager,
    private val subscriptionManager: SubscriptionManager,
    private val podcastManager: PodcastManager,
) : AccountViewModel() {

    val signInState = MutableLiveData<SignInState>().apply { value = SignInState.Empty }

    /** Which step the screen is showing. Starts at the email. */
    val step = MutableLiveData<Step>().apply { value = Step.Email }

    // Both of the above are set with `value =` and read back synchronously by the actions;
    // postValue would queue the delivery and leave the value unset on the reading thread.

    private fun errorUpdate(error: SignInError, add: Boolean) {
        val errors = mutableSetOf<SignInError>()
        when (val existingState = signInState.value) {
            is SignInState.Failure -> {
                errors.addAll(existingState.errors)
            }

            else -> {}
        }
        if (add) errors.add(error) else errors.remove(error)
        if (errors.isEmpty()) {
            signInState.value = SignInState.Empty
        } else {
            signInState.value = SignInState.Failure(errors = errors, message = null)
        }
    }

    fun updateEmail(value: String) {
        val valueClean = value.trim()
        email.value = valueClean
        code.value = ""
        val addError = !isEmailValid(valueClean)
        errorUpdate(SignInError.INVALID_EMAIL, addError)
    }

    fun updateCode(value: String) {
        // Digits only, so a paste or an autofill that carries spaces does not look like a wrong code.
        val digits = value.filter { it.isDigit() }.take(CODE_LENGTH)
        code.value = digits
        errorUpdate(SignInError.INVALID_CODE, digits.isNotEmpty() && digits.length != CODE_LENGTH)
    }

    fun clearValues() {
        updateEmail("")
        step.value = Step.Email
        signInState.value = SignInState.Empty
    }

    fun clearServerError() {
        errorUpdate(SignInError.SERVER, false)
    }

    /** Ask for a code, then show the code step. Also the resend. */
    fun requestCode() {
        val address = email.value
        if (address.isNullOrEmpty() || !isEmailValid(address)) {
            return
        }
        signInState.postValue(SignInState.Loading)
        viewModelScope.launch {
            when (val result = syncManager.aurisRequestEmailCode(address)) {
                is CodeRequestResult.Requested -> {
                    step.postValue(Step.Code)
                    signInState.postValue(SignInState.Empty)
                }

                // A failed *request*, never a statement about the address: an unknown email is the
                // sign-up path, and the service answers 202 even when a send limit stopped it mailing.
                is CodeRequestResult.Failed -> {
                    signInState.postValue(SignInState.Failure(mutableSetOf(SignInError.SERVER), result.message))
                }
            }
        }
    }

    fun signIn() {
        val address = email.value
        val enteredCode = code.value
        if (address.isNullOrEmpty() || enteredCode.isNullOrEmpty()) {
            return
        }
        if (enteredCode.length != CODE_LENGTH) {
            updateCode(enteredCode)
            return
        }
        signInState.postValue(SignInState.Loading)

        subscriptionManager.clearCachedMembership()
        viewModelScope.launch {
            val result = syncManager.aurisSignInWithEmailCode(
                email = address,
                code = enteredCode,
                signInSource = SignInSource.UserInitiated.SignInViewModel,
            )
            when (result) {
                is LoginResult.Success -> {
                    podcastManager.refreshPodcastsAfterSignIn()
                    signInState.postValue(SignInState.Success)
                }

                is LoginResult.Failed -> {
                    // Stay on the code step: the service allows several attempts, and a typo or
                    // an expired code needs only a fresh code, not a new request.
                    val errors = mutableSetOf(SignInError.SERVER)
                    signInState.postValue(SignInState.Failure(errors, result.message))
                }
            }
        }
    }

    fun backToEmail() {
        step.value = Step.Email
        code.value = ""
        errorUpdate(SignInError.INVALID_CODE, false)
        signInState.value = SignInState.Empty
    }

    enum class Step { Email, Code }

    companion object {
        const val CODE_LENGTH = 6
    }
}

enum class SignInError(@StringRes val message: Int) {
    INVALID_EMAIL(LR.string.error_invalid_email_address),
    INVALID_CODE(LR.string.sign_in_email_code_field),
    SERVER(LR.string.error_server_failed),
}

sealed class SignInState {
    object Empty : SignInState()
    object Loading : SignInState()
    object Success : SignInState()
    data class Failure(val errors: MutableSet<SignInError>, val message: String?) : SignInState()
}
