package au.com.shiftyjelly.pocketcasts.crashlogging

import kotlinx.coroutines.flow.Flow

/** The Auris account ID (the session's `account.id`), never the email or a device identity. */
@JvmInline
value class User(val id: String)

interface ObserveUser {
    fun invoke(): Flow<User?>
}
