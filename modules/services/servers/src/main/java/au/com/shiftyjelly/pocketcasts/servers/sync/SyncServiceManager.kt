package au.com.shiftyjelly.pocketcasts.servers.sync

import android.os.Build
import au.com.shiftyjelly.pocketcasts.models.entity.PlaylistEntity
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncRequest
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncResponse
import au.com.shiftyjelly.pocketcasts.models.to.StatsBundle
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.di.Cached
import au.com.shiftyjelly.pocketcasts.servers.di.InterceptorModule
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailCodeRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailSignInRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisGoogleSignInRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisRefreshRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisTermsAcceptance
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisTermsRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.forgotpassword.ForgotPasswordRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.forgotpassword.ForgotPasswordResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.history.HistoryYearResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.history.HistoryYearSyncRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceApproveRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceAuthorizeRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceAuthorizeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceTokenRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceTokenResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.ExchangeSonosResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.LoginGoogleRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.LoginPocketCastsRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.LoginTokenRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.login.LoginTokenResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.register.RegisterRequest
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.extensions.parseIsoDate
import com.google.protobuf.StringValue
import com.pocketcasts.service.api.BookmarksResponse
import com.pocketcasts.service.api.EpisodesResponse
import com.pocketcasts.service.api.Playback2026Archetype
import com.pocketcasts.service.api.PodcastRatingAddRequest
import com.pocketcasts.service.api.PodcastRatingResponse
import com.pocketcasts.service.api.PodcastRatingShowRequest
import com.pocketcasts.service.api.PodcastRatingsResponse
import com.pocketcasts.service.api.PodcastsEpisodesRequest
import com.pocketcasts.service.api.ReferralCodeResponse
import com.pocketcasts.service.api.ReferralRedemptionRequest
import com.pocketcasts.service.api.ReferralRedemptionResponse
import com.pocketcasts.service.api.ReferralValidationResponse
import com.pocketcasts.service.api.StarredEpisodesResponse
import com.pocketcasts.service.api.SupportFeedbackRequest
import com.pocketcasts.service.api.SyncUpdateRequest
import com.pocketcasts.service.api.SyncUpdateResponse
import com.pocketcasts.service.api.UpNextResponse
import com.pocketcasts.service.api.UserPlaylistListResponse
import com.pocketcasts.service.api.UserPodcastListResponse
import com.pocketcasts.service.api.UuidsRequest
import com.pocketcasts.service.api.WebFeedCreateRequest
import com.pocketcasts.service.api.WebFeedCreateResponse
import com.pocketcasts.service.api.WinbackResponse
import com.pocketcasts.service.api.bookmarkRequest
import com.pocketcasts.service.api.userPlaylistListRequest
import com.pocketcasts.service.api.userPodcastListRequest
import dagger.Lazy
import io.reactivex.Completable
import io.reactivex.Single
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import retrofit2.HttpException
import retrofit2.Response

/**
 * The only class outside of the server module that should use this class is the
 * repository module's SyncManager class. Consider using that instead of this class.
 *
 * Pocket Casts endpoints are sent without the account session credential: its audience is the
 * Auris origins (docs/specs/accounts.md), and the Auris routes carry it as an explicit parameter
 * or via the origin-gated interceptor.
 */
@Singleton
open class SyncServiceManager @Inject constructor(
    private val service: SyncService,
    private val accountService: au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccountService,
    val settings: Settings,
    @Cached val cache: Lazy<Cache>,
    appPlatform: AppPlatform,
) {

    companion object {
        const val SCOPE_MOBILE = "mobile"
        const val SCOPE_TV = "tv"
        const val SCOPE_WATCH = "watch"

        // Credentials come from UserFileAuthInterceptor, not from the URL.
        internal const val USER_FILE_PLAYBACK_PATH = "/files/url/token/"

        private val userPodcastListRequest = userPodcastListRequest {
            v = Settings.SYNC_API_VERSION.toString()
            m = Settings.SYNC_API_MODEL
        }

        private val userPlaylistListRequest = userPlaylistListRequest {
            v = Settings.SYNC_API_VERSION.toString()
            m = Settings.SYNC_API_MODEL
        }
    }

    private val scope = when (appPlatform) {
        AppPlatform.Tv -> SCOPE_TV
        AppPlatform.WearOs -> SCOPE_WATCH
        AppPlatform.Phone, AppPlatform.Automotive -> SCOPE_MOBILE
    }

    suspend fun register(email: String, password: String): LoginTokenResponse {
        val request = RegisterRequest(email = email, password = password, scope = scope)
        return service.register(request)
    }

    suspend fun login(email: String, password: String): LoginTokenResponse {
        val request = LoginPocketCastsRequest(email = email, password = password, scope = scope)
        return service.loginPocketCasts(request)
    }

    suspend fun loginGoogle(idToken: String): LoginTokenResponse {
        val request = LoginGoogleRequest(idToken = idToken, scope = scope)
        return service.loginGoogle(request)
    }

    /**
     * Update the access token using the refresh token.
     * If any 4xx is returned the user should be logged out and asked to login.
     */
    suspend fun loginToken(refreshToken: RefreshToken): LoginTokenResponse {
        val request = LoginTokenRequest(refreshToken = refreshToken)
        return service.loginToken(request)
    }

    /**
     * Refresh the Auris account session (`POST /api/v1/account/refresh`,
     * docs/specs/accounts.md#tokens). The answer carries a rotated refresh token: store it, because
     * replaying the old one revokes the whole chain.
     *
     * The only refresh the app issues; the legacy `/user/token` route has no caller left.
     */
    suspend fun aurisRefresh(refreshToken: RefreshToken): AurisSession = accountService.aurisRefresh(AurisRefreshRequest(refreshToken = refreshToken))

    /**
     * Ask the account service to email a sign-in code (`POST /api/v1/account/email-code`).
     *
     * The service answers `202` whether or not the address has an account, and whether or not a code
     * was actually sent, so that the endpoint cannot be used to discover which emails are
     * registered. That is why the answer carries nothing to branch on.
     */
    suspend fun aurisEmailCode(email: String) {
        val response = accountService.aurisEmailCode(AurisEmailCodeRequest(email = email))
        if (!response.isSuccessful) {
            // A 429 or 5xx must not advance the user to the code step: nothing was sent.
            throw HttpException(response)
        }
    }

    /**
     * Exchange a Google ID token for a session (`POST /api/v1/account/google`).
     *
     * The token is one Credential Manager obtained for the Auris client ID, which the server checks
     * as the audience; a token minted for another app is rejected there, not here.
     */
    suspend fun aurisGoogleSignIn(idToken: String, termsVersion: String): AurisSession = accountService.aurisGoogleSignIn(AurisGoogleSignInRequest(idToken = idToken, termsVersion = termsVersion))

    /**
     * Exchange an emailed code for a session (`POST /api/v1/account/email`). Signing in and signing
     * up are the same call: a new address gets an account.
     *
     * The blocking form is used so a wrong or expired code — `401 invalid_code` — can be told apart
     * from the service not answering, which a thrown [retrofit2.HttpException] alone does not
     * reliably separate from a network failure at the call site.
     */
    suspend fun aurisEmailSignIn(email: String, code: String, termsVersion: String): AurisSession {
        val response = accountService.aurisEmailSignInBlocking(
            AurisEmailSignInRequest(email = email, code = code, termsVersion = termsVersion),
        )
        if (!response.isSuccessful) {
            throw HttpException(response)
        }
        return response.body() ?: throw IllegalStateException("Auris email sign-in answered ${response.code()} with no session")
    }

    /**
     * Accept the current terms for the signed-in account (`POST /api/v1/account/terms`). The
     * route needs the session's bearer — the same one every account route carries — and answers
     * `200` with a fresh session whose account reads `terms_current: true`; the token the call
     * carried is refused until it expires, so the caller must adopt the returned token. An older
     * version than the server's current one is refused `409 terms_outdated`, which the caller
     * surfaces rather than retries.
     */
    suspend fun aurisAcceptTerms(accessToken: AccessToken, termsVersion: String): AurisTermsAcceptance = accountService.aurisAcceptTerms(
        authorization = "Bearer ${accessToken.value}",
        request = AurisTermsRequest(termsVersion = termsVersion),
    )

    suspend fun deviceAuthorize(): DeviceAuthorizeResponse {
        val request = DeviceAuthorizeRequest(scope = scope)
        return service.deviceAuthorize(request)
    }

    suspend fun deviceToken(deviceCode: String): DeviceTokenResponse {
        val request = DeviceTokenRequest(deviceCode = deviceCode)
        return service.deviceToken(request)
    }

    suspend fun deviceApprove(token: AccessToken, userCode: String, approve: Boolean) {
        val request = DeviceApproveRequest(userCode = userCode, deny = !approve)
        service.deviceApprove(request)
    }

    suspend fun forgotPassword(email: String): ForgotPasswordResponse {
        val request = ForgotPasswordRequest(email = email)
        return service.forgotPassword(request)
    }

    suspend fun exchangeSonos(token: AccessToken): ExchangeSonosResponse {
        return service.exchangeSonos()
    }

    suspend fun emailChange(newEmail: String, password: String, token: AccessToken): UserChangeResponse {
        val request = EmailChangeRequest(
            newEmail,
            password,
            scope,
        )
        return service.emailChange(request)
    }

    suspend fun deleteAccount(token: AccessToken): UserChangeResponse = service.deleteAccount()

    /**
     * Deletes the Auris account (`DELETE /api/v1/account`, docs/specs/accounts.md).
     *
     * The route answers `204 No Content`, so there is no body to read: success is the status code.
     * The Auris origin is the session's audience, so the explicit header is allowed here.
     * The token comes from getCacheTokenOrLogin, the one retry path.
     */
    suspend fun aurisDeleteAccount(token: AccessToken): Response<Unit> = // The Auris origin is the session's audience, so the explicit header is allowed here.
        // The token comes from getCacheTokenOrLogin, the one retry path.
        accountService.aurisDeleteAccount("Bearer ${token.value}")

    suspend fun updatePassword(newPassword: String, oldPassword: String, token: AccessToken): LoginTokenResponse {
        val request = UpdatePasswordRequest(newPassword = newPassword, oldPassword = oldPassword, scope = scope)
        return service.updatePassword(request = request)
    }

    fun redeemPromoCode(code: String, token: AccessToken): Single<PromoCodeResponse> {
        val request = PromoCodeRequest(code)
        return service.redeemPromoCode(request)
    }

    fun validatePromoCode(code: String): Single<PromoCodeResponse> = service.validatePromoCode(PromoCodeRequest(code))

    suspend fun namedSettings(request: NamedSettingsRequest, token: AccessToken): NamedSettingsResponse = service.namedSettings(request)

    suspend fun syncUpdateOrThrow(token: AccessToken, request: SyncUpdateRequest): SyncUpdateResponse {
        return service.syncUpdate(request)
    }

    suspend fun upNextSync(request: UpNextSyncRequest, token: AccessToken): UpNextSyncResponse = service.upNextSync(request)

    suspend fun upNextSyncProtobuf(request: com.pocketcasts.service.api.UpNextSyncRequest, token: AccessToken): UpNextResponse = service.upNextSyncProtobuf(request)

    suspend fun getLastSyncAtOrThrow(token: AccessToken): String = service.getLastSyncAt(buildBasicRequest()).lastSyncAt ?: ""

    suspend fun getHomeFolder(token: AccessToken): UserPodcastListResponse = service.getPodcastList(userPodcastListRequest)

    suspend fun getPodcastEpisodes(podcastUuid: String, token: AccessToken): PodcastEpisodesResponse {
        val request = PodcastEpisodesRequest(podcastUuid)
        return service.getPodcastEpisodes(request)
    }

    suspend fun getFilters(token: AccessToken): List<PlaylistEntity> {
        val response = service.getFilterList(buildBasicRequest())
        return response.filters?.mapNotNull { it.toFilter() } ?: emptyList()
    }

    suspend fun getPlaylists(token: AccessToken): UserPlaylistListResponse {
        return service.getPlaylists(userPlaylistListRequest)
    }

    suspend fun getBookmarks(token: AccessToken): BookmarksResponse {
        return service.getBookmarkList(bookmarkRequest {})
    }

    suspend fun getWhatsNewReadMessageIds(messageIds: Collection<String>, token: AccessToken): Set<String> {
        return service.getWhatsNewReadState(uuidsRequest(messageIds)).uuidsList.toSet()
    }

    suspend fun markWhatsNewAsRead(messageIds: Collection<String>, token: AccessToken) {
        service.markWhatsNewAsRead(uuidsRequest(messageIds)).throwUnlessSuccessful()
    }

    suspend fun markWhatsNewAsUnread(messageIds: Collection<String>, token: AccessToken) {
        service.markWhatsNewAsUnread(uuidsRequest(messageIds)).throwUnlessSuccessful()
    }

    suspend fun getPlayback2026Archetype(token: AccessToken): Playback2026Archetype {
        return service.getPlayback2026Archetype().archetype
    }

    private fun uuidsRequest(messageIds: Collection<String>) = UuidsRequest.newBuilder().addAllUuids(messageIds).build()

    private fun Response<*>.throwUnlessSuccessful() {
        if (!isSuccessful) throw HttpException(this)
    }

    suspend fun getEpisodes(request: PodcastsEpisodesRequest, token: AccessToken): EpisodesResponse {
        return service.getEpisodes(request)
    }

    suspend fun historySync(request: HistorySyncRequest, token: AccessToken): HistorySyncResponse = service.historySync(request)

    /**
     * Retrieve listening history for a year.
     * @param year The year to get the user's listening history from.
     * @param count When true only returns a count instead of the full list of episodes.
     */
    suspend fun historyYear(year: Int, count: Boolean, token: AccessToken): HistoryYearResponse {
        val request = HistoryYearSyncRequest(count = count, year = year)
        return service.historyYear(request)
    }

    fun episodeSync(request: EpisodeSyncRequest, token: AccessToken): Completable = service.episodeProgressSync(request)

    suspend fun subscriptionStatus(token: AccessToken): SubscriptionStatusResponse = service.subscriptionStatus()

    suspend fun subscriptionPurchase(
        request: SubscriptionPurchaseRequest,
        token: AccessToken,
    ): SubscriptionStatusResponse = service.subscriptionPurchase(request)

    suspend fun getFiles(token: AccessToken): Response<FilesResponse> = service.getFiles()

    suspend fun postFiles(files: List<FilePost>, token: AccessToken): Response<Void> {
        val body = FilePostBody(files)
        return service.postFiles(body)
    }

    suspend fun getFileUploadUrl(file: FileUploadData, token: AccessToken): String = service.getFileUploadUrl(file).url

    suspend fun getFileUploadStatus(episodeUuid: String, token: AccessToken): Boolean = service.getFileUploadStatus(episodeUuid).success

    suspend fun getFileImageUploadUrl(imageData: FileImageUploadData, token: AccessToken): String = service.getFileImageUploadUrl(imageData).url

    suspend fun uploadToServer(episode: UserEpisode, url: String, onProgress: (Float) -> Unit) {
        val path = episode.downloadedFilePath ?: throw IllegalStateException("File is not downloaded")
        val file = File(path)
        val requestBody = ProgressRequestBody.create((episode.fileType ?: "audio/mp3").toMediaType(), file, onProgress)
        service.uploadFile(url, requestBody)
    }

    suspend fun uploadImageToServer(imageFile: File, url: String) {
        val requestBody = imageFile.asRequestBody("image/png".toMediaType())
        service.uploadFile(url, requestBody)
    }

    suspend fun deleteImageFromServer(episode: UserEpisode, token: AccessToken): Response<Void> = service.deleteImageFile(episode.uuid)

    suspend fun deleteFromServer(episode: UserEpisode, token: AccessToken): Response<Void> = service.deleteFile(episode.uuid)

    fun getPlaybackUrl(episode: UserEpisode): String = "${Settings.SERVER_API_URL}$USER_FILE_PLAYBACK_PATH${episode.uuid}"

    suspend fun getSignedPlaybackUrl(episode: UserEpisode, token: AccessToken): String = service.getFilePlaybackUrl(episode.uuid).url

    suspend fun getUserEpisode(uuid: String, token: AccessToken): Response<ServerFile> = service.getFile(uuid)

    suspend fun loadStats(token: AccessToken): StatsBundle {
        val response = service.loadStats(StatsSummaryRequest(deviceId = settings.getUniqueDeviceId()))
        // Convert the strings to a map of longs
        val values = response.filter { (it.value as? String)?.toLongOrNull() != null }.mapValues { (it.value as? String)?.toLong() ?: 0 }
        val startedAt = (response[StatsBundle.SERVER_KEY_STARTED_AT] as? String)?.parseIsoDate()
        return StatsBundle(values, startedAt)
    }

    suspend fun getFileUsage(token: AccessToken): FileAccount = service.getFilesUsage()

    suspend fun addPodcastRating(podcastUuid: String, rate: Int, token: AccessToken): PodcastRatingResponse {
        val request = PodcastRatingAddRequest.newBuilder()
            .setPodcastUuid(podcastUuid)
            .setPodcastRating(rate)
            .build()
        return service.addPodcastRating(request)
    }

    suspend fun getPodcastRating(podcastUuid: String, token: AccessToken): PodcastRatingResponse {
        val request = PodcastRatingShowRequest.newBuilder()
            .setPodcastUuid(podcastUuid)
            .build()
        return service.getPodcastRating(request)
    }

    suspend fun getPodcastRatings(token: AccessToken): PodcastRatingsResponse? {
        return service.getPodcastRatings().body()
    }

    suspend fun sendAnonymousFeedback(subject: String, inbox: String, message: String): Response<Void> {
        val request = SupportFeedbackRequest.newBuilder()
            .setSubject(subject)
            .setInbox(inbox)
            .setMessage(message)
            .build()
        return service.sendAnonymousFeedback(request)
    }

    suspend fun sendFeedback(subject: String, inbox: String, message: String, token: AccessToken): Response<Void> {
        val request = SupportFeedbackRequest.newBuilder()
            .setSubject(subject)
            .setInbox(inbox)
            .setMessage(message)
            .build()
        return service.sendFeedback(request)
    }

    suspend fun getStarredEpisodes(token: AccessToken): StarredEpisodesResponse {
        return service.getStarredEpisodes()
    }

    suspend fun createWebFeedPodcast(token: AccessToken, url: String): WebFeedCreateResponse {
        val request = WebFeedCreateRequest.newBuilder()
            .setUrl(url)
            .build()
        return service.createWebFeedPodcast(request)
    }

    suspend fun pollWebFeedPodcast(token: AccessToken, pollUuid: String, url: String): WebFeedCreateResponse {
        val request = WebFeedCreateRequest.newBuilder()
            .setPollUuid(StringValue.of(pollUuid))
            .setUrl(url)
            .build()
        return service.createWebFeedPodcast(request)
    }

    // Referral
    suspend fun getReferralCode(token: AccessToken): Response<ReferralCodeResponse> {
        return service.getReferralCode()
    }

    suspend fun getWinbackOffer(token: AccessToken): Response<WinbackResponse> {
        return service.getWinbackOffer()
    }

    suspend fun validateReferralCode(token: AccessToken, code: String): Response<ReferralValidationResponse> {
        return service.validateReferralCode(code)
    }

    suspend fun redeemReferralCode(token: AccessToken, code: String): Response<ReferralRedemptionResponse> {
        val request = ReferralRedemptionRequest.newBuilder()
            .setCode(code)
            .build()
        return service.redeemReferralCode(request)
    }

    suspend fun signOut() {
        withContext(Dispatchers.IO) { cache.get().evictAll() }
    }

    private fun buildBasicRequest(): BasicRequest {
        return BasicRequest(
            model = Settings.SYNC_API_MODEL,
            version = Settings.SYNC_API_VERSION,
        )
    }

    private fun addDeviceFields(fields: MutableMap<String, String>) {
        with(fields) {
            put("device", settings.getUniqueDeviceId())
            put("v", Settings.PARSER_VERSION)
            // Pocket Casts' servers read the version pair from these fields (same pin as the
            // user agent), so they stay at the pair those servers have always seen.
            put("av", InterceptorModule.PC_PINNED_VERSION_NAME)
            put("ac", InterceptorModule.PC_PINNED_VERSION_CODE)
            put("dt", "2")
            put("c", Locale.getDefault().country)
            put("l", Locale.getDefault().language)
            put("m", Build.MODEL)
        }
    }
}
