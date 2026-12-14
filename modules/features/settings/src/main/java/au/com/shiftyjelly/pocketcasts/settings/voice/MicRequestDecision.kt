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

    /** Do nothing. */
    data object None : Outcome

    /**
     * The user toggled voice. Rationale must NOT be consulted only after the
     * request: it is also false before the app has ever asked, so the launch
     * decision reads it BEFORE launching and pairs it with the record that
     * the app has asked once. Rationale false + already asked means the
     * system will never show the dialog again (the permanently-denied case):
     * the app's settings page is the only useful path, on THIS enable.
     */
    fun onToggle(
        checked: Boolean,
        granted: Boolean,
        rationale: Boolean,
        askedBefore: Boolean,
    ): Outcome = when {
        !checked -> None
        granted -> None
        !rationale && askedBefore -> AppSettingsPage
        else -> SystemDialog
    }

    /**
     * The launched request came back. A denial here is just the user
     * declining (including a Back dismissal of the first dialog): nothing
     * happens at the result — the NEXT enable re-reads the rationale and
     * routes through onToggle. Only a grant changes anything (none needed
     * here; the caller refreshes its granted state).
     */
    fun onPermissionResult(granted: Boolean): Outcome = None
}
