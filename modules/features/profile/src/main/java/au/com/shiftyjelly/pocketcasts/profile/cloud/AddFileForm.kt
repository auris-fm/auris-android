package au.com.shiftyjelly.pocketcasts.profile.cloud

/**
 * What the Add File form allows. The entitlement grants every Plus feature,
 * and saving a file is local only (no Pocket Casts call), so the form is
 * always editable, never locked and never shows an upgrade banner.
 */
internal data class AddFileForm(
    val isReadOnly: Boolean,
    val isUpgradeVisible: Boolean,
    val isImageClickable: Boolean,
) {
    companion object {
        val Editable = AddFileForm(
            isReadOnly = false,
            isUpgradeVisible = false,
            isImageClickable = true,
        )
    }
}
