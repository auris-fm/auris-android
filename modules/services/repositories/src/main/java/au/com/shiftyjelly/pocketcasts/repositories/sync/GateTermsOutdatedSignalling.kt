package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.servers.sync.TermsOutdatedSignalling
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The production [TermsOutdatedSignalling]: the server's terms_outdated answer starts the
 * [TermsAcceptanceGate] hold, which also raises the updated-terms notice. The gate is reached
 * lazily, so signalling never forces the gate's graph edge before the object graph has settled.
 */
@Singleton
class GateTermsOutdatedSignalling @Inject constructor(
    private val gate: dagger.Lazy<TermsAcceptanceGate>,
) : TermsOutdatedSignalling {
    override fun onTermsOutdated() {
        gate.get().markOutdated()
    }
}
