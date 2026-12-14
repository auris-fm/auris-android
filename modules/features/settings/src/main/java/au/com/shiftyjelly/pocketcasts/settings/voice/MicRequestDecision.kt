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

    sealed interface ResultOutcome

    /** The decline just made the rationale true: persist "declined once". */
    data object RecordDecline : ResultOutcome

    /** Nothing to record from this result. */
    data object NothingToRecord : ResultOutcome

    /**
     * The user toggled voice. Both the rationale and the persisted
     * "declined once" record are read BEFORE the launch: rationale is also
     * false before the app has ever asked, so the record is what separates
     * "never asked / still asking" from "the system will never ask again"
     * (permanently denied — the app's settings page is the only useful path,
     * opened on THIS enable). A Back dismissal never sets the record, so the
     * dialog shows again on the next enable.
     */
    fun onToggle(
        checked: Boolean,
        granted: Boolean,
        rationale: Boolean,
        declinedOnce: Boolean,
    ): Outcome = when {
        !checked -> None
        granted -> None
        !rationale && declinedOnce -> AppSettingsPage
        else -> SystemDialog
    }

    /**
     * The launched request came back. A denial that flipped the rationale to
     * true is a real decline: record it (persisted; survives a rebuilt
     * screen). A denial with the rationale still false is a Back dismissal or
     * a silent system deny — record nothing, so the dialog shows again.
     */
    fun onPermissionResult(granted: Boolean, rationaleNow: Boolean): ResultOutcome =
        if (!granted && rationaleNow) RecordDecline else NothingToRecord
}
