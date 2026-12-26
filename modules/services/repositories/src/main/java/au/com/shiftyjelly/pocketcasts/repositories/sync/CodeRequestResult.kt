package au.com.shiftyjelly.pocketcasts.repositories.sync

/**
 * What came back from asking the account service to email a sign-in code.
 *
 * Deliberately not a success/failure about the *address*. `POST /api/v1/account/email-code` answers
 * `202` even when it sends nothing, because a request can exceed the send limits, so a `202` does not
 * promise a code was mailed. [Requested] means the service accepted our request; the screen shows the
 * code entry step either way, and offers a resend rather than claiming a delivery it cannot confirm.
 */
sealed class CodeRequestResult {
    /** The service accepted the request. A code may reach the address; we are not told whether one will. */
    data object Requested : CodeRequestResult()

    /**
     * The request did not reach the service, or it answered with an error.
     *
     * [message] is for the user. It says the request could not be sent, never anything about the
     * address — "no such account" is not something this endpoint, or this app, can know.
     */
    data class Failed(val message: String) : CodeRequestResult()
}
