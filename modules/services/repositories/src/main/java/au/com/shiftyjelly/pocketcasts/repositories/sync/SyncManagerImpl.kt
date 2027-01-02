package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.content.Context
import au.com.shiftyjelly.pocketcasts.analytics.AnalyticsTracker
import au.com.shiftyjelly.pocketcasts.models.entity.Bookmark
import au.com.shiftyjelly.pocketcasts.models.entity.PlaylistEntity
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncRequest
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncResponse
import au.com.shiftyjelly.pocketcasts.models.to.StatsBundle
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.TermsOfService
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationManager
import au.com.shiftyjelly.pocketcasts.repositories.notification.OnboardingNotificationType
import au.com.shiftyjelly.pocketcasts.repositories.podcast.UploadProgressManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.toUploadData
import au.com.shiftyjelly.pocketcasts.servers.model.AuthResultModel
import au.com.shiftyjelly.pocketcasts.servers.sync.EpisodeSyncRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.FileAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.FileImageUploadData
import au.com.shiftyjelly.pocketcasts.servers.sync.FilePost
import au.com.shiftyjelly.pocketcasts.servers.sync.FilesResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.servers.sync.NamedSettingsCaller
import au.com.shiftyjelly.pocketcasts.servers.sync.NamedSettingsRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.NamedSettingsResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.PodcastEpisodesResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.PromoCodeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.ServerFile
import au.com.shiftyjelly.pocketcasts.servers.sync.SubscriptionPurchaseRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.SubscriptionStatusResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.UpNextSyncRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.UpNextSyncResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.UserChangeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.bookmark.toBookmark
import au.com.shiftyjelly.pocketcasts.servers.sync.exception.RefreshTokenExpiredException
import au.com.shiftyjelly.pocketcasts.servers.sync.history.HistoryYearResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceAuthorizeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.ExchangeSonosResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.LoginTokenResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.parseErrorResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.parseTokenErrorResponse
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.LoginIdentityType
import com.automattic.eventhorizon.OnboardingFlowType
import com.automattic.eventhorizon.UserAccountCreatedEvent
import com.automattic.eventhorizon.UserAccountCreationFailedEvent
import com.automattic.eventhorizon.UserAccountDeletedEvent
import com.automattic.eventhorizon.UserEmailUpdatedEvent
import com.automattic.eventhorizon.UserPasswordResetEvent
import com.automattic.eventhorizon.UserPasswordUpdatedEvent
import com.automattic.eventhorizon.UserSignedInEvent
import com.automattic.eventhorizon.UserSignedInWatchFromPhoneEvent
import com.automattic.eventhorizon.UserSigninFailedEvent
import com.automattic.eventhorizon.UserSigninWatchFromPhoneFailedEvent
import com.jakewharton.rxrelay2.BehaviorRelay
import com.pocketcasts.service.api.BookmarksResponse
import com.pocketcasts.service.api.EpisodesResponse
import com.pocketcasts.service.api.Playback2026Archetype
import com.pocketcasts.service.api.PodcastRatingResponse
import com.pocketcasts.service.api.PodcastRatingsResponse
import com.pocketcasts.service.api.PodcastsEpisodesRequest
import com.pocketcasts.service.api.ReferralCodeResponse
import com.pocketcasts.service.api.ReferralRedemptionResponse
import com.pocketcasts.service.api.ReferralValidationResponse
import com.pocketcasts.service.api.StarredEpisodesResponse
import com.pocketcasts.service.api.SyncUpdateRequest
import com.pocketcasts.service.api.SyncUpdateResponse
import com.pocketcasts.service.api.UpNextResponse
import com.pocketcasts.service.api.UserPlaylistListResponse
import com.pocketcasts.service.api.UserPodcastListResponse
import com.pocketcasts.service.api.WebFeedCreateResponse
import com.pocketcasts.service.api.WinbackResponse
import com.squareup.moshi.Moshi
import dagger.hilt.android.qualifiers.ApplicationContext
import io.reactivex.Completable
import io.reactivex.Single
import java.io.File
import java.net.HttpURLConnection
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.rx2.rxSingle
import retrofit2.HttpException
import retrofit2.Response
import timber.log.Timber
import au.com.shiftyjelly.pocketcasts.localization.R as LR
import com.pocketcasts.service.api.UpNextSyncRequest as UpNextSyncRequestProtobuf

@Singleton
class SyncManagerImpl @Inject constructor(
    private val eventHorizon: EventHorizon,
    @ApplicationContext private val context: Context,
    private val settings: Settings,
    private val syncAccountManager: SyncAccountManager,
    private val syncServiceManager: SyncServiceManager,
    private val sessionRefresher: AurisSessionRefresher,
    private val termsAcceptanceGate: TermsSessionFeeding,
    private val termsOutdated: TermsOutdatedReading,
    private val termsHoldActionSignal: TermsHoldActionSignal,
    private val moshi: Moshi,
    private val notificationManager: NotificationManager,
) : NamedSettingsCaller,
    SyncManager {

    private companion object {
        /** The account service's error code for a wrong or expired emailed code. */
        const val AURIS_INVALID_CODE = "invalid_code"

        /** The account service's error code for an account (or app) on older terms. */
        const val AURIS_TERMS_OUTDATED = "terms_outdated"
        const val MAX_POLL_ATTEMPTS = 20
        const val NO_REDIRECT_PATH = "none"
    }

    override val isLoggedInObservable = BehaviorRelay.create<Boolean>().apply {
        accept(isLoggedIn())
    }

// Account

    override suspend fun emailChange(newEmail: String, password: String): UserChangeResponse {
        val result = getCacheTokenOrLogin(accountRoute = true) { token ->
            syncServiceManager.emailChange(newEmail, password, token)
        }
        if (result.success == true) {
            syncAccountManager.setEmail(newEmail)
            eventHorizon.track(UserEmailUpdatedEvent)
        }
        return result
    }

    override suspend fun deleteAccount(): UserChangeResponse {
        // The Auris account service owns this account: /user/delete would ask Pocket Casts to
        // delete an account it does not have, leaving the real one alive. The route answers 204,
        // so the outcome is the status code and not a body. A refusal status is thrown as an
        // HttpException so the token retry in getCacheTokenOrLogin runs — a 15-minute-old token
        // must not surface as "HTTP 401".
        val outcome = getCacheTokenOrLogin(accountRoute = true) { token ->
            val response = syncServiceManager.aurisDeleteAccount(token)
            if (response.code() == HttpURLConnection.HTTP_UNAUTHORIZED) throw HttpException(response)
            response
        }
        val result = UserChangeResponse(
            success = outcome.isSuccessful,
            message = if (outcome.isSuccessful) null else "HTTP ${outcome.code()}",
        )
        if (result.success == true) {
            eventHorizon.track(UserAccountDeletedEvent)
            // The account no longer exists on the server, so the app must go through the whole
            // sign-out path — not only the AccountManager removal — whatever screen is in front:
            // the session-end path also tears down the voice-sharing consent and local data for
            // this account, the same way a switch or a manual sign-out does. A refusal deliberately
            // does NOT reach here — signing out on a failed deletion would destroy a session
            // without having deleted anything.
            signOut(action = {})
        }
        return result
    }

    override suspend fun updatePassword(newPassword: String, oldPassword: String) {
        val response = getCacheTokenOrLogin { token ->
            val response = syncServiceManager.updatePassword(newPassword, oldPassword, token)
            eventHorizon.track(UserPasswordUpdatedEvent)
            response
        }
        syncAccountManager.setRefreshToken(response.refreshToken)
        syncAccountManager.setAccessToken(response.accessToken)
    }

    override fun isLoggedIn(): Boolean = syncAccountManager.isLoggedIn()

    override fun isGoogleLogin(): Boolean = getLoginIdentity() == LoginIdentity.Google

    override fun getLoginIdentity(): LoginIdentity? = syncAccountManager.getLoginIdentity()

    override fun getEmail(): String? = syncAccountManager.getEmail()

    override fun getUuid(): String? = syncAccountManager.getUuid()

    override fun emailFlow() = syncAccountManager.emailFlow().distinctUntilChanged()

    override suspend fun getAccessToken(account: Account): AccessToken = syncAccountManager.peekAccessToken(account)
        ?: fetchAccessToken(account)

    override fun getRefreshToken(): RefreshToken? = syncAccountManager.getRefreshToken()

    private suspend fun fetchAccessToken(account: Account): AccessToken {
        // The single refresher owns the /refresh: the lock, the raced-refresh early return and the
        // one refusal decision (401 on /refresh) all live there (docs/specs/accounts.md#tokens).
        LogBuffer.i(LogBuffer.TAG_BACKGROUND_TASKS, "Refreshing the account session")
        return when (val outcome = sessionRefresher.renew(syncAccountManager.peekAccessToken(account))) {
            is SessionRenewal.Renewed -> outcome.accessToken

            is SessionRenewal.Refused -> throw RefreshTokenExpiredException()

            is SessionRenewal.Unavailable -> {
                val cause = outcome.cause ?: Exception("The account service did not answer the refresh")
                LogBuffer.e(LogBuffer.TAG_BACKGROUND_TASKS, cause, "Unable to fetch access token.")
                throw cause
            }
        }
    }

    override suspend fun signOut(action: suspend () -> Unit) {
        syncServiceManager.signOut()
        action()
        syncAccountManager.signOut()
        isLoggedInObservable.accept(false)
    }

    override suspend fun loginWithGoogle(
        idToken: String,
        signInSource: SignInSource,
        flow: OnboardingFlowType,
    ): LoginResult = handleLogin(signInSource, LoginIdentity.Google, flow) {
        syncServiceManager.loginGoogle(idToken)
    }

    override suspend fun loginWithToken(
        token: RefreshToken,
        loginIdentity: LoginIdentity,
        signInSource: SignInSource,
    ): LoginResult = handleLogin(signInSource, loginIdentity) {
        syncServiceManager.loginToken(token)
    }

    override suspend fun aurisRequestEmailCode(email: String): CodeRequestResult = try {
        syncServiceManager.aurisEmailCode(email)
        // The service answers 202 for a known and an unknown address alike, on purpose. Reporting
        // "sent" for both is not a guess; it is the only thing the service told us.
        CodeRequestResult.Requested
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "Failed to request an Auris sign-in code")
        // A raw exception message is transport vocabulary ("Unable to resolve host…"); the user
        // gets the fixed wording.
        CodeRequestResult.Failed("Could not send the code. Check your connection and try again.")
    }

    /**
     * The session the account service returns is already everything the app stores: the account id,
     * both tokens and the expiry. Unlike the Pocket Casts login there is no user record to fetch on
     * top, so the session is committed straight to [SyncAccountManager] and the app is signed in
     * when this returns.
     */
    override suspend fun aurisSignInWithEmailCode(
        email: String,
        code: String,
        signInSource: SignInSource,
    ): LoginResult {
        val loginResult = try {
            val session = syncServiceManager.aurisEmailSignIn(email = email, code = code, termsVersion = TermsOfService.CURRENT_VERSION)
            syncAccountManager.addAccount(
                email = session.account.email ?: email,
                uuid = session.account.id,
                refreshToken = session.refreshToken,
                accessToken = session.accessToken,
                loginIdentity = LoginIdentity.EmailCode,
            )
            // The session is also the terms answer: an existing account on older terms signs
            // in but reads outdated. Only after the account is committed — a failed commit
            // would otherwise leave the hold saved on a device that is still signed out.
            termsAcceptanceGate.updateFromSession(session.account)
            isLoggedInObservable.accept(true)
            settings.setFullySignedOut(false)
            settings.setLastModified(null)
            LoginResult.Success(
                AuthResultModel(
                    token = session.accessToken,
                    uuid = session.account.id,
                    // Sign-in and sign-up are one call and the answer does not say which
                    // happened, so nothing downstream may treat this as a known-account fact.
                    isNewAccount = false,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            Timber.e(e, "The Auris account service refused the emailed code")
            LoginResult.Failed(message = aurisSignInFailureMessage(e), messageId = null)
        } catch (e: Exception) {
            Timber.e(e, "Failed to sign in to the Auris account with an email code")
            LoginResult.Failed(message = "Could not sign in. Check your connection and try again.", messageId = null)
        }
        trackSignIn(loginResult, signInSource, LoginIdentity.EmailCode)
        return loginResult
    }

    /**
     * Google sign-in through the account service.
     *
     * Same commit as the emailed code: the session is the account, with no `/user/…` record on top.
     */
    override suspend fun aurisSignInWithGoogle(
        idToken: String,
        signInSource: SignInSource,
        flow: OnboardingFlowType,
    ): LoginResult {
        val loginResult = try {
            val session = syncServiceManager.aurisGoogleSignIn(idToken, termsVersion = TermsOfService.CURRENT_VERSION)
            syncAccountManager.addAccount(
                // The spec leaves email optional on a Google sign-in; Account("") throws, so the
                // account is named by its id when no email came with the session.
                email = session.account.email ?: session.account.id,
                uuid = session.account.id,
                refreshToken = session.refreshToken,
                accessToken = session.accessToken,
                loginIdentity = LoginIdentity.Google,
            )
            termsAcceptanceGate.updateFromSession(session.account)
            isLoggedInObservable.accept(true)
            settings.setFullySignedOut(false)
            settings.setLastModified(null)
            LoginResult.Success(
                AuthResultModel(
                    token = session.accessToken,
                    uuid = session.account.id,
                    // The service does not say whether this created the account; a Google sign-in
                    // that created one is still a first sign-in, which is what this flag drives.
                    isNewAccount = false,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to sign in to the Auris account with Google")
            LoginResult.Failed(message = "Could not sign in with Google. Check your connection and try again.", messageId = null)
        }
        trackSignIn(loginResult, signInSource, LoginIdentity.Google, flow = flow)
        return loginResult
    }

    override suspend fun loginWithEmailAndPassword(
        email: String,
        password: String,
        signInSource: SignInSource,
    ): LoginResult = handleLogin(signInSource, LoginIdentity.PocketCasts) {
        syncServiceManager.login(email = email, password = password)
    }

    override suspend fun deviceAuthorize(): DeviceAuthorizeResponse {
        return syncServiceManager.deviceAuthorize()
    }

    override suspend fun deviceApprove(userCode: String, approve: Boolean) = getCacheTokenOrLogin { token ->
        syncServiceManager.deviceApprove(token, userCode, approve)
    }

    override suspend fun loginWithDeviceAuth(
        deviceCode: String,
        signInSource: SignInSource,
        isNewAccount: Boolean,
    ): LoginResult {
        return try {
            val response = syncServiceManager.deviceToken(deviceCode)
            val email = response.email.orEmpty()
            val uuid = response.uuid.orEmpty()
            syncAccountManager.addAccount(
                email = email,
                uuid = uuid,
                refreshToken = response.refreshToken,
                accessToken = response.accessToken,
                loginIdentity = LoginIdentity.QrCode,
            )
            isLoggedInObservable.accept(true)
            settings.setFullySignedOut(false)
            settings.setLastModified(null)
            val result = AuthResultModel(
                token = response.accessToken,
                uuid = uuid,
                isNewAccount = isNewAccount,
            )
            trackSignIn(LoginResult.Success(result), signInSource, LoginIdentity.QrCode)
            LoginResult.Success(result)
        } catch (ex: HttpException) {
            val tokenError = ex.parseTokenErrorResponse(moshi)
            val result = LoginResult.Failed(
                message = tokenError?.errorDescription ?: context.resources.getString(LR.string.error_login_failed),
                messageId = tokenError?.error,
            )
            if (tokenError?.error != "authorization_pending" && tokenError?.error != "expired_token") {
                trackSignIn(result, signInSource, LoginIdentity.QrCode, isNewAccount)
            }
            result
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Timber.e(ex, "Device auth failed")
            val result = exceptionToAuthResult(exception = ex, fallbackMessage = LR.string.error_login_failed)
            trackSignIn(result, signInSource, LoginIdentity.QrCode, isNewAccount)
            result
        }
    }

    private suspend fun handleLogin(
        signInSource: SignInSource,
        loginIdentity: LoginIdentity,
        flow: OnboardingFlowType = OnboardingFlowType.Unknown,
        loginFunction: suspend () -> LoginTokenResponse,
    ): LoginResult {
        val loginResult = try {
            val response = loginFunction()
            val result = handleTokenResponse(loginIdentity = loginIdentity, response = response)
            LoginResult.Success(result)
        } catch (ex: Exception) {
            Timber.e(ex, "Failed to sign in with Auris")
            exceptionToAuthResult(exception = ex, fallbackMessage = LR.string.error_login_failed)
        }

        trackSignIn(loginResult, signInSource, loginIdentity, flow = flow)

        return loginResult
    }

    override suspend fun createUserWithEmailAndPassword(
        email: String,
        password: String,
        signInSource: SignInSource.UserInitiated,
        flow: OnboardingFlowType,
    ): LoginResult {
        val loginResult = try {
            val response = syncServiceManager.register(email = email, password = password)
            val result = handleTokenResponse(loginIdentity = LoginIdentity.PocketCasts, response = response)
            LoginResult.Success(result)
        } catch (ex: Exception) {
            Timber.e(ex, "Failed to create an Auris account")
            exceptionToAuthResult(exception = ex, fallbackMessage = LR.string.server_login_unable_to_create_account)
        }
        trackRegister(loginResult, signInSource, flow)
        return loginResult
    }

    override suspend fun forgotPassword(email: String, onSuccess: () -> Unit, onError: (String) -> Unit) {
        try {
            val response = syncServiceManager.forgotPassword(email = email)
            if (response.success) {
                eventHorizon.track(UserPasswordResetEvent)
                onSuccess()
            } else {
                onError(response.message)
            }
        } catch (ex: Exception) {
            Timber.e(ex, "Failed to reset password.")
            onError(context.resources.getString(LR.string.profile_reset_password_failed))
        }
    }

// User Episodes / Files

    override suspend fun getFiles(): Response<FilesResponse> = getCacheTokenOrLogin { token ->
        syncServiceManager.getFiles(token)
    }

    override suspend fun getFileUsage(): FileAccount = getCacheTokenOrLogin { token ->
        syncServiceManager.getFileUsage(token)
    }

    override suspend fun postFiles(files: List<FilePost>): Response<Void> = getCacheTokenOrLogin { token ->
        syncServiceManager.postFiles(files, token)
    }

    override suspend fun getFileUploadStatus(episodeUuid: String): Boolean = getCacheTokenOrLogin { token ->
        syncServiceManager.getFileUploadStatus(episodeUuid, token)
    }

    override suspend fun uploadFileToServer(episode: UserEpisode) {
        val url = getCacheTokenOrLogin { token ->
            syncServiceManager.getFileUploadUrl(episode.toUploadData(), token)
        }
        syncServiceManager.uploadToServer(episode, url) { progress ->
            UploadProgressManager.pushProgress(episode.uuid, progress)
        }
    }

    override suspend fun uploadImageToServer(episode: UserEpisode, imageFile: File) {
        val uploadUrl = getCacheTokenOrLogin { token ->
            val imageData = FileImageUploadData(episode.uuid, imageFile.length(), "image/png")
            syncServiceManager.getFileImageUploadUrl(imageData, token)
        }
        syncServiceManager.uploadImageToServer(imageFile, uploadUrl)
    }

    override suspend fun deleteImageFromServer(episode: UserEpisode): Response<Void> = getCacheTokenOrLogin { token ->
        syncServiceManager.deleteImageFromServer(episode, token)
    }

    override suspend fun deleteFromServer(episode: UserEpisode): Response<Void> = getCacheTokenOrLogin { token ->
        syncServiceManager.deleteFromServer(episode, token)
    }

    override fun getPlaybackUrl(episode: UserEpisode): String = syncServiceManager.getPlaybackUrl(episode)

    override suspend fun getSignedPlaybackUrl(episode: UserEpisode): String = getCacheTokenOrLogin { token ->
        syncServiceManager.getSignedPlaybackUrl(episode, token)
    }

    override suspend fun getUserEpisode(uuid: String): ServerFile? {
        // If the user doesn't have an active subscription, do not bother grabbing the file
        if (settings.cachedMembership.value.subscription == null) {
            return null
        }
        val response = getCacheTokenOrLogin { token ->
            syncServiceManager.getUserEpisode(uuid, token)
        }
        return when {
            response.isSuccessful -> checkNotNull(response.body())
            response.code() == HttpURLConnection.HTTP_NOT_FOUND -> null
            else -> throw HttpException(response)
        }
    }

// History

    override suspend fun historySync(request: HistorySyncRequest): HistorySyncResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.historySync(request, token)
    }

    override suspend fun historyYear(year: Int, count: Boolean): HistoryYearResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.historyYear(year, count, token)
    }

// Subscription

    override suspend fun subscriptionStatus(): SubscriptionStatusResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.subscriptionStatus(token)
    }

    override suspend fun subscriptionPurchase(request: SubscriptionPurchaseRequest): SubscriptionStatusResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.subscriptionPurchase(request, token)
    }

    override fun redeemPromoCodeRxSingle(code: String): Single<PromoCodeResponse> = getCacheTokenOrLoginRxSingle { token ->
        syncServiceManager.redeemPromoCode(code, token)
    }

    override fun validatePromoCodeRxSingle(code: String): Single<PromoCodeResponse> = syncServiceManager.validatePromoCode(code)

// Sync

    override suspend fun syncUpdateOrThrow(request: SyncUpdateRequest): SyncUpdateResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.syncUpdateOrThrow(token, request)
    }

    override suspend fun getLastSyncAtOrThrow(): String = getCacheTokenOrLogin { token ->
        syncServiceManager.getLastSyncAtOrThrow(token)
    }

    override suspend fun getHomeFolderOrThrow(): UserPodcastListResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getHomeFolder(token)
    }

    override suspend fun getPlaylistsOrThrow(): UserPlaylistListResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getPlaylists(token)
    }

    override suspend fun getBookmarksOrThrow(): BookmarksResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getBookmarks(token)
    }

    override suspend fun getEpisodesOrThrow(request: PodcastsEpisodesRequest): EpisodesResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getEpisodes(request, token)
    }

    override suspend fun getPodcastEpisodes(podcastUuid: String): PodcastEpisodesResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getPodcastEpisodes(podcastUuid, token)
    }

    override fun episodeSyncRxCompletable(request: EpisodeSyncRequest): Completable = getCacheTokenOrLoginRxCompletable { token ->
        syncServiceManager.episodeSync(request, token)
    }

    override suspend fun getStarredEpisodesOrThrow(): StarredEpisodesResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getStarredEpisodes(token)
    }

    override suspend fun createWebFeedPodcast(url: String): WebFeedCreateResponse {
        var response = getCacheTokenOrLogin { token ->
            syncServiceManager.createWebFeedPodcast(token = token, url = url)
        }
        var pollCount = 0
        while (response.hasPollUuid() && pollCount < MAX_POLL_ATTEMPTS) {
            delay((pollCount + 1) * 1_000L)
            val pollUuid = response.pollUuid
            response = getCacheTokenOrLogin { token ->
                syncServiceManager.pollWebFeedPodcast(token = token, pollUuid = pollUuid, url = url)
            }
            pollCount++
        }
        return response
    }

    // What's New
    override suspend fun getWhatsNewReadMessageIds(messageIds: Collection<String>) = getCacheTokenOrLogin { token ->
        syncServiceManager.getWhatsNewReadMessageIds(messageIds, token)
    }

    override suspend fun markWhatsNewAsRead(messageIds: Collection<String>) = getCacheTokenOrLogin { token ->
        syncServiceManager.markWhatsNewAsRead(messageIds, token)
    }

    override suspend fun markWhatsNewAsUnread(messageIds: Collection<String>) = getCacheTokenOrLogin { token ->
        syncServiceManager.markWhatsNewAsUnread(messageIds, token)
    }

    // Playback
    override suspend fun getPlayback2026Archetype(): Playback2026Archetype = getCacheTokenOrLogin { token ->
        syncServiceManager.getPlayback2026Archetype(token)
    }

    // Rating

    override suspend fun addPodcastRating(podcastUuid: String, rate: Int): PodcastRatingResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.addPodcastRating(podcastUuid, rate, token)
    }

    override suspend fun getPodcastRating(podcastUuid: String): PodcastRatingResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.getPodcastRating(podcastUuid, token)
    }

    override suspend fun getPodcastRatings(): PodcastRatingsResponse? = getCacheTokenOrLogin { token ->
        syncServiceManager.getPodcastRatings(token)
    }

    // Other

    override suspend fun exchangeSonos(): ExchangeSonosResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.exchangeSonos(token)
    }

    override suspend fun getFilters(): List<PlaylistEntity> = getCacheTokenOrLogin { token ->
        syncServiceManager.getFilters(token)
    }

    override suspend fun getBookmarks(): List<Bookmark> {
        return getCacheTokenOrLogin { token ->
            syncServiceManager.getBookmarks(token).bookmarksList.map { it.toBookmark() }
        }
    }

    override suspend fun sendAnonymousFeedback(subject: String, inbox: String, message: String): Response<Void> {
        return syncServiceManager.sendAnonymousFeedback(subject, inbox, message)
    }

    override suspend fun sendFeedback(subject: String, inbox: String, message: String): Response<Void> = getCacheTokenOrLogin { token ->
        syncServiceManager.sendFeedback(subject, inbox, message, token)
    }

    override suspend fun loadStats(): StatsBundle = getCacheTokenOrLogin { token ->
        syncServiceManager.loadStats(token)
    }

    override suspend fun namedSettings(
        request: NamedSettingsRequest,
    ): NamedSettingsResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.namedSettings(request, token)
    }

    override suspend fun upNextSync(request: UpNextSyncRequest): UpNextSyncResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.upNextSync(request, token)
    }

    override suspend fun upNextSyncProtobuf(request: UpNextSyncRequestProtobuf): UpNextResponse = getCacheTokenOrLogin { token ->
        syncServiceManager.upNextSyncProtobuf(request, token)
    }

    // Referral
    override suspend fun getReferralCode(): Response<ReferralCodeResponse> {
        return getCacheTokenOrLogin { token ->
            syncServiceManager.getReferralCode(token)
        }
    }

    override suspend fun getWinbackOffer(): Response<WinbackResponse> {
        return getCacheTokenOrLogin { token ->
            syncServiceManager.getWinbackOffer(token)
        }
    }

    override suspend fun validateReferralCode(code: String): Response<ReferralValidationResponse> {
        return getCacheTokenOrLogin { token ->
            syncServiceManager.validateReferralCode(token, code)
        }
    }

    override suspend fun redeemReferralCode(code: String): Response<ReferralRedemptionResponse> {
        return getCacheTokenOrLogin { token ->
            syncServiceManager.redeemReferralCode(token, code)
        }
    }

// private methods

    /**
     * The account service answers a rejected code with `401 invalid_code`
     * (docs/specs/cloud-api.md#conventions). A user who mistyped a digit gets told to check the code,
     * not a generic login failure — and every other answer stays generic, because the only thing
     * they share is that sign-in did not happen.
     */
    private fun aurisSignInFailureMessage(exception: HttpException): String {
        val error = try {
            exception.response()?.errorBody()?.string()
        } catch (e: Exception) {
            null
        }
        // Match on the code, not the status: a 401 is also what a bad token gets, and only
        // `invalid_code` says the code itself is wrong or expired.
        return when {
            error?.contains(AURIS_INVALID_CODE) == true ->
                "That code is not right, or it has expired. Request a new one."

            // A `409 terms_outdated` means the server's current terms are newer than the
            // version this build shows: no input of the user's can fix that, only an update.
            error?.contains(AURIS_TERMS_OUTDATED) == true ->
                "These terms are out of date. Update the app and sign in again."

            else ->
                "Could not sign in. Check your connection and try again."
        }
    }

    private fun exceptionToAuthResult(exception: Exception, fallbackMessage: Int): LoginResult.Failed {
        val resources = context.resources
        var message: String? = null
        var messageId: String? = null
        if (exception is HttpException) {
            val errorResponse = exception.parseErrorResponse(moshi)
            message = errorResponse?.messageLocalized(resources)
            messageId = errorResponse?.messageId
        }
        message = message ?: resources.getString(fallbackMessage)
        return LoginResult.Failed(message = message, messageId = messageId)
    }

    private suspend fun trackSignIn(
        loginResult: LoginResult,
        signInSource: SignInSource,
        loginIdentity: LoginIdentity,
        isNewAccount: Boolean = false,
        flow: OnboardingFlowType = OnboardingFlowType.Unknown,
    ) {
        val event = when (loginResult) {
            is LoginResult.Success -> {
                when (signInSource) {
                    SignInSource.WatchPhoneSync -> {
                        UserSignedInWatchFromPhoneEvent
                    }

                    is SignInSource.UserInitiated -> {
                        if (loginResult.result.isNewAccount) {
                            notificationManager.updateUserFeatureInteraction(OnboardingNotificationType.Sync)
                            UserAccountCreatedEvent(
                                source = loginIdentity.analyticsValue,
                                sourceInCode = signInSource.analyticsValue,
                                redirectPath = NO_REDIRECT_PATH,
                                flow = flow,
                            )
                        } else {
                            UserSignedInEvent(
                                source = loginIdentity.analyticsValue,
                                sourceInCode = signInSource.analyticsValue,
                                redirectPath = NO_REDIRECT_PATH,
                            )
                        }
                    }
                }
            }

            is LoginResult.Failed -> {
                val errorCodeValue = loginResult.messageId ?: AnalyticsTracker.INVALID_OR_NULL_VALUE
                when (signInSource) {
                    SignInSource.WatchPhoneSync -> {
                        UserSigninWatchFromPhoneFailedEvent(
                            errorCode = errorCodeValue,
                        )
                    }

                    is SignInSource.UserInitiated -> {
                        if (isNewAccount) {
                            UserAccountCreationFailedEvent(
                                errorCode = errorCodeValue,
                            )
                        } else {
                            UserSigninFailedEvent(
                                source = loginIdentity.analyticsValue,
                                sourceInCode = signInSource.analyticsValue,
                                errorCode = errorCodeValue,
                            )
                        }
                    }
                }
            }
        }
        eventHorizon.track(event)
    }

    private suspend fun trackRegister(
        loginResult: LoginResult,
        signInSource: SignInSource.UserInitiated,
        flow: OnboardingFlowType,
    ) {
        val event = when (loginResult) {
            is LoginResult.Success -> {
                notificationManager.updateUserFeatureInteraction(OnboardingNotificationType.Sync)
                UserAccountCreatedEvent(
                    source = LoginIdentityType.Password,
                    sourceInCode = signInSource.analyticsValue,
                    redirectPath = NO_REDIRECT_PATH,
                    flow = flow,
                )
            }

            is LoginResult.Failed -> {
                val errorCodeValue = loginResult.messageId ?: AnalyticsTracker.INVALID_OR_NULL_VALUE
                UserAccountCreationFailedEvent(
                    errorCode = errorCodeValue,
                )
            }
        }
        eventHorizon.track(event)
    }

    private suspend fun downloadTokens(
        email: String,
        refreshToken: RefreshToken,
        signInType: AccountConstants.SignInType,
    ): LoginTokenResponse = when (signInType) {
        AccountConstants.SignInType.Password -> syncServiceManager.login(email = email, password = refreshToken.value)
        AccountConstants.SignInType.Tokens -> syncServiceManager.loginToken(refreshToken = refreshToken)
    }

    /**
     * The central hold (docs/specs/accounts.md#accounts, mirroring iOS's TokenHelper): while the
     * account still owes a terms acceptance, signed-in requests are held — thrown, not sent, so
     * the caller sees a failure this pass and the next session answer can lift it. Account
     * routes pass [accountRoute] (the acceptance itself, email change, account deletion): the
     * hold must never block the paths that let the user resolve the hold or manage the account.
     */
    override suspend fun <T> getCacheTokenOrLogin(accountRoute: Boolean, serverCall: suspend (token: AccessToken) -> T): T {
        if (!accountRoute && isLoggedIn() && termsOutdated.outdated.value) {
            // The held action raises the notice (foreground) or its one background notification
            // (docs/specs/accounts.md, After "Not now"): a manual sync in the foreground opens
            // the notice without waiting for a server answer, and any held background call
            // posts it. Both are capped by the app layer.
            termsHoldActionSignal.request()
            throw TermsHoldException()
        }
        if (isLoggedIn()) {
            val token = syncAccountManager.getAccessToken() ?: renewSession(null)
            return try {
                serverCall(token)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // The stored token was refused. One retry through the refresher: if another path
                // already rotated, the refresher hands back the fresh token without a second call.
                if (isHttpUnauthorized(ex)) {
                    serverCall(renewSession(token))
                } else {
                    throw ex
                }
            }
        } else {
            return serverCall(renewSession(null))
        }
    }

    /**
     * The one renew every retry path goes through, so a sync call and a cloud call that both hit a
     * `401` queue on the refresher instead of each spending the stored refresh token (whose
     * rotation makes the second spender a replay the service answers by revoking the chain).
     */
    private suspend fun renewSession(observedAccessToken: AccessToken?): AccessToken = when (val outcome = sessionRefresher.renew(observedAccessToken)) {
        is SessionRenewal.Renewed -> outcome.accessToken

        is SessionRenewal.Refused -> throw RefreshTokenExpiredException()

        is SessionRenewal.Unavailable ->
            throw outcome.cause
                ?: Exception("The account service did not answer the refresh")
    }

    /**
     * The Rx door to the same central hold as [getCacheTokenOrLogin]: while the account still
     * owes a terms acceptance, a signed-in request errors with [TermsHoldException] and nothing
     * is sent. None of the Rx callers are account routes, so there is no exemption here.
     */
    private fun <T : Any> getCacheTokenOrLoginRxSingle(serverCall: (token: AccessToken) -> Single<T>): Single<T> {
        if (isLoggedIn()) {
            if (termsOutdated.outdated.value) {
                termsHoldActionSignal.request()
                return Single.error(TermsHoldException())
            }
            return rxSingle {
                syncAccountManager.getAccessToken() ?: throw RuntimeException("Failed to get token")
            }
                .flatMap { token -> serverCall(token) }
                // refresh invalid
                .onErrorResumeNext { throwable ->
                    return@onErrorResumeNext if (isHttpUnauthorized(throwable)) {
                        refreshTokenRxSingle().flatMap { token -> serverCall(token) }
                    }
                    // re-throw this error because it's not recoverable from here
                    else {
                        Single.error(throwable)
                    }
                }
        } else {
            return refreshTokenRxSingle().flatMap { token -> serverCall(token) }
        }
    }

    private fun getCacheTokenOrLoginRxCompletable(serverCall: (token: AccessToken) -> Completable): Completable {
        return getCacheTokenOrLoginRxSingle { token ->
            serverCall(token).toSingleDefault(Unit)
        }.ignoreElement()
    }

    private fun refreshTokenRxSingle(): Single<AccessToken> {
        syncAccountManager.invalidateAccessToken()
        return rxSingle {
            syncAccountManager.getAccessToken() ?: throw RuntimeException("Failed to get token")
        }.doOnError {
            LogBuffer.e(LogBuffer.TAG_BACKGROUND_TASKS, it, "Refresh token threw an error.")
        }
    }

    private fun isHttpUnauthorized(throwable: Throwable?): Boolean {
        return throwable is HttpException && throwable.code() == 401
    }

    private fun isHttpClientError(throwable: Throwable?): Boolean {
        return throwable is HttpException && throwable.code() in 400..499
    }

    private fun handleTokenResponse(loginIdentity: LoginIdentity, response: LoginTokenResponse): AuthResultModel {
        LogBuffer.i(LogBuffer.TAG_BACKGROUND_TASKS, "Signed in successfully")
        // Store details in android account manager
        syncAccountManager.addAccount(
            email = response.email,
            uuid = response.uuid,
            refreshToken = response.refreshToken,
            accessToken = response.accessToken,
            loginIdentity = loginIdentity,
        )
        isLoggedInObservable.accept(true)

        settings.setFullySignedOut(false)
        settings.setLastModified(null)

        return AuthResultModel(
            token = response.accessToken,
            uuid = response.uuid,
            isNewAccount = response.isNew,
        )
    }
}
