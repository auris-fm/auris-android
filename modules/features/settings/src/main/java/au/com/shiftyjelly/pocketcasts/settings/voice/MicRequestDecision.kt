package au.com.shiftyjelly.pocketcasts.settings.voice

/**
 * The microphone request policy for Settings → Voice Control enable (and the
 * intro's step 3, part C). Sealed so the call site cannot invent outcomes.
 */
object MicRequestDecision {
    sealed interface Outcome

    /** Launch ActivityResultContracts.RequestPermission — the system dialog. */
    data object SystemDialog : Outcome

    /** Open ACTION_APPLICATION_DETAILS_SETTINGS — the app's settings page. */
    data object AppSettingsPage : Outcome

    /** Do nothing this tap (e.g. permission already granted). */
    data object None : Outcome

    /**
     * The user toggled voice on. Rationale must NOT be consulted here: it is
     * also false before the app has ever asked (reviewer 83f9f388), and the
     * first ask must always show the dialog.
     */
    fun beforeFirstRequest(granted: Boolean): Outcome =
        if (granted) None else SystemDialog

    /**
     * The launched request came back. Judged from the request's own result:
     * denied AND the system will never show the dialog again (rationale
     * false) means permanently denied — open the app's settings page.
     */
    fun afterRequest(granted: Boolean, rationale: Boolean): Outcome =
        if (granted) {
            None
        } else if (rationale) {
            // Plain deny: nothing extra; the next enable re-asks.
            SystemDialog
        } else {
            // Permanently denied: the system will never show the dialog
            // again, so the app's settings page is the only useful path.
            AppSettingsPage
        }
}
