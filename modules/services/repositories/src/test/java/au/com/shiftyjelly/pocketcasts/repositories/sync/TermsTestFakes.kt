package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount

/** Records nothing: a control that bypasses the terms rule. */
internal object NoTermsFeeding : TermsSessionFeeding {
    override fun updateFromSession(account: AurisAccount) = Unit
}

/** A mutable read half, for tests that need the hold to flip mid-test. */
internal class MutableTermsReading(initial: Boolean = false) : TermsOutdatedReading {
    val flow = kotlinx.coroutines.flow.MutableStateFlow(initial)
    override val outdated: kotlinx.coroutines.flow.StateFlow<Boolean> = flow
}
