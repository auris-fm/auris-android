package au.com.shiftyjelly.pocketcasts.repositories.user

import au.com.shiftyjelly.pocketcasts.crashlogging.ObserveUser
import au.com.shiftyjelly.pocketcasts.crashlogging.User
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.rx2.asFlow

/**
 * Reports the Sentry user: the Auris account ID while signed in, and nothing when signed out
 * (feedback-and-error-triage.md). Never the email, a Pocket Casts ID or a device identity.
 */
class ObserveTrackableUser @Inject constructor(
    private val syncManager: SyncManager,
) : ObserveUser {
    override fun invoke(): Flow<User?> {
        return syncManager.isLoggedInObservable.asFlow().map { isLoggedIn ->
            if (isLoggedIn) {
                syncManager.getUuid()?.let(::User)
            } else {
                null
            }
        }.distinctUntilChanged()
    }
}
