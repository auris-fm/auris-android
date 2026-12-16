package au.com.shiftyjelly.pocketcasts.repositories.user

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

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

    /**
     * Runs every registered hook, in registration order, each in its own fence: BOUNDED by
     * [HOOK_TIMEOUT_MS] so no hook can stall sign-out, and catching [Exception] (never
     * `runCatching`, which would swallow [CancellationException] and let a cancelled sign-out
     * carry on).
     */
    suspend fun runAll() {
        hooks.forEach { hook ->
            try {
                withTimeoutOrNull(HOOK_TIMEOUT_MS) { hook.beforeSignOut() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failing hook must never block sign-out; the next hook still runs.
            }
        }
    }

    companion object {
        /** The whole-sign-out budget a single hook may consume. */
        const val HOOK_TIMEOUT_MS = 5_000L
    }
}
