@file:Suppress("DEPRECATION")

package au.com.shiftyjelly.pocketcasts.account.viewmodel

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResult
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.account.onboarding.components.GoogleSignInAvailability
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.repositories.subscription.SubscriptionManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.LoginResult
import au.com.shiftyjelly.pocketcasts.repositories.sync.SignInSource
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.utils.Util
import au.com.shiftyjelly.pocketcasts.utils.extensions.isGooglePlayServicesAvailableSuccess
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.LoginIdentityType
import com.automattic.eventhorizon.OnboardingFlowType
import com.automattic.eventhorizon.SetupAccountButtonTappedEvent
import com.automattic.eventhorizon.SetupAccountButtonType
import com.automattic.eventhorizon.SsoStartedEvent
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.launch
import au.com.shiftyjelly.pocketcasts.account.onboarding.components.googleSignInAvailability as routingAvailability

@HiltViewModel
class GoogleSignInButtonViewModel @Inject constructor(
    private val eventHorizon: EventHorizon,
    @ApplicationContext private val context: Context,
    private val podcastManager: PodcastManager,
    private val syncManager: SyncManager,
    private val subscriptionManager: SubscriptionManager,
) : ViewModel() {

    private val credentialManager: CredentialManager by lazy { CredentialManager.create(context) }

    companion object {
        /**
         * The one availability check (docs/specs/accounts.md#apps): whenever Google sign-in
         * cannot work — no client ID in the build, or no Play Services on the device — the
         * button stays, disabled, with the device note, and the terms line leaves Google out.
         */
        internal fun googleSignInAvailability(context: Context): GoogleSignInAvailability = routingAvailability(
            configured = isGoogleSignInConfigured(Settings.GOOGLE_SIGN_IN_SERVER_CLIENT_ID),
            playServicesAvailable = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailableSuccess(context),
        )

        /**
         * Whether a Google client ID is configured at all.
         *
         * Without one there is nothing to request an ID token for, and the service has no audience
         * it would accept, so the button cannot work (docs/specs/accounts.md#apps) and renders
         * disabled with the device note. Split out from [googleSignInAvailability] so the rule
         * can be tested: the shipped value is a compile-time constant and cannot be varied in
         * a test.
         */
        internal fun isGoogleSignInConfigured(clientId: String?): Boolean = !clientId.isNullOrBlank()
    }

    /**
     * Try to sign in with Google One Tap.
     */
    fun startGoogleOneTapSignIn(
        flow: OnboardingFlow?,
        onSuccess: (GoogleSignInState, Subscription?) -> Unit,
        onError: suspend () -> Unit,
        activity: Activity,
        onLegacySignInIntent: (Intent) -> Unit,
    ) {
        if (flow != null) {
            eventHorizon.track(
                SsoStartedEvent(
                    source = LoginIdentityType.Google,
                ),
            )
            eventHorizon.track(
                SetupAccountButtonTappedEvent(
                    flow = flow.analyticsValue,
                    button = SetupAccountButtonType.ContinueWithGoogle,
                ),
            )
        } else if (!Util.isAutomotive(context)) {
            throw IllegalArgumentException("OnboardingFlow must be provided for non-automotive devices")
        }

        viewModelScope.launch {
            try {
                val googleIdOption: GetSignInWithGoogleOption = GetSignInWithGoogleOption.Builder(
                    serverClientId = Settings.GOOGLE_SIGN_IN_SERVER_CLIENT_ID,
                ).setNonce(UUID.randomUUID().toString()).build()

                val request: GetCredentialRequest = GetCredentialRequest.Builder()
                    .addCredentialOption(googleIdOption)
                    .build()
                val result = credentialManager.getCredential(
                    request = request,
                    context = activity,
                )
                val credential = result.credential as CustomCredential
                if (credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val googleIdTokenCredential = GoogleIdTokenCredential
                        .createFrom(credential.data)

                    signInWithGoogleToken(
                        idToken = googleIdTokenCredential.idToken,
                        flow = flow,
                        onSuccess = onSuccess,
                        onError = onError,
                    )
                } else {
                    LogBuffer.e(LogBuffer.TAG_INVALID_STATE, "Failed to sign in with Google One Tap")
                    onError()
                }
            } catch (e: Exception) {
                if (e !is GetCredentialCancellationException) {
                    LogBuffer.e(LogBuffer.TAG_CRASH, e, "Unable to sign in with Google One Tap")

                    try {
                        launchLegacyGoogleSignIn(onLegacySignInIntent)
                    } catch (e: Exception) {
                        LogBuffer.e(LogBuffer.TAG_CRASH, e, "Failed to launch legacy Google login")
                        onError()
                    }
                }
            }
        }
    }

    private fun launchLegacyGoogleSignIn(onLegacySignInIntent: (Intent) -> Unit) {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(Settings.GOOGLE_SIGN_IN_SERVER_CLIENT_ID)
            .requestEmail()
            .build()

        val googleSignInClient = GoogleSignIn.getClient(context, gso)
        onLegacySignInIntent(googleSignInClient.signInIntent)
    }

    /**
     * Handle the response from the legacy Google Sign-In intent.
     */
    fun onGoogleLegacySignInResult(
        result: ActivityResult,
        flow: OnboardingFlow?,
        onSuccess: (GoogleSignInState, Subscription?) -> Unit,
        onError: () -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val credential = Identity.getSignInClient(context).getSignInCredentialFromIntent(result.data)
                val idToken = credential.googleIdToken ?: throw Exception("Unable to sign in because no token was returned.")
                signInWithGoogleToken(
                    idToken = idToken,
                    flow = flow,
                    onSuccess = onSuccess,
                    onError = onError,
                )
            } catch (e: Exception) {
                LogBuffer.e(
                    LogBuffer.TAG_CRASH,
                    e,
                    "Unable to get sign in credentials from legacy Google Sign-In result.",
                )
                onError()
            }
        }
    }

    private suspend fun signInWithGoogleToken(
        idToken: String,
        flow: OnboardingFlow?,
        onSuccess: (GoogleSignInState, Subscription?) -> Unit,
        onError: suspend () -> Unit,
    ) {
        // The account service, not the Pocket Casts endpoint: this ID token was minted for the
        // Auris client ID, which is the audience the service checks.
        val authResult = syncManager.aurisSignInWithGoogle(
            idToken = idToken,
            signInSource = SignInSource.UserInitiated.Onboarding,
            flow = flow?.analyticsValue ?: OnboardingFlowType.Unknown,
        )

        when (authResult) {
            is LoginResult.Success -> {
                podcastManager.refreshPodcastsAfterSignIn()
                val subscription = subscriptionManager.fetchFreshSubscription()
                onSuccess(GoogleSignInState(isNewAccount = authResult.result.isNewAccount), subscription)
            }

            is LoginResult.Failed -> {
                onError()
            }
        }
    }
}
