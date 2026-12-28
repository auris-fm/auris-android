package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Records nothing: a control that bypasses the terms rule. */
internal object NoTermsFeeding : TermsSessionFeeding {
    override fun updateFromSession(account: AurisAccount) = Unit
}

/** A reading that never holds — for callers and controls that bypass the terms rule. */
internal object TermsNeverOutdated : TermsOutdatedReading {
    override val outdated = MutableStateFlow(false)
}

/** A mutable read half, for tests that need the hold to flip mid-test. */
internal class MutableTermsReading(initial: Boolean = false) : TermsOutdatedReading {
    val flow = kotlinx.coroutines.flow.MutableStateFlow(initial)
    override val outdated: StateFlow<Boolean> = flow
}
