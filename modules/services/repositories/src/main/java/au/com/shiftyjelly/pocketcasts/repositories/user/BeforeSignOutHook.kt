package au.com.shiftyjelly.pocketcasts.repositories.user

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Work that must happen while the signed-in account's credential still exists, BEFORE the account
 * is removed (@spec 1282b162). The voice-sharing pending off is the first user: its bearer is minted
 * from the account's session refresh token, so it can only be sent before removal.
 *
 * Implementations register through [BeforeSignOutHooks] from their own module (the voice module
 * cannot be a dependency of this one). A hook must be quick and must never throw: sign-out has to
 * finish whatever the hook's answer.
 */
fun interface BeforeSignOutHook {
    suspend fun beforeSignOut()
}

@Singleton
class BeforeSignOutHooks @Inject constructor() {
    @Volatile
    private var hooks: List<BeforeSignOutHook> = emptyList()

    fun register(hook: BeforeSignOutHook) {
        hooks = hooks + hook
    }

    /** Runs every registered hook, in registration order, each in its own failure fence. */
    suspend fun runAll() {
        hooks.forEach { hook ->
            runCatching { hook.beforeSignOut() }
        }
    }
}
