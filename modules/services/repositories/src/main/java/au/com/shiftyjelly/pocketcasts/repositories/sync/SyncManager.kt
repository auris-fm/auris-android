package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import au.com.shiftyjelly.pocketcasts.models.entity.Bookmark
import au.com.shiftyjelly.pocketcasts.models.entity.PlaylistEntity
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncRequest
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncResponse
import au.com.shiftyjelly.pocketcasts.models.to.StatsBundle
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.EpisodeSyncRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.FileAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.FilePost
import au.com.shiftyjelly.pocketcasts.servers.sync.FilesResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.servers.sync.NamedSettingsCaller
import au.com.shiftyjelly.pocketcasts.servers.sync.PodcastEpisodesResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.PromoCodeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.ServerFile
import au.com.shiftyjelly.pocketcasts.servers.sync.SubscriptionPurchaseRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.SubscriptionStatusResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.UpNextSyncRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.UpNextSyncResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.UserChangeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.history.HistoryYearResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceAuthorizeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.ExchangeSonosResponse
import com.automattic.eventhorizon.OnboardingFlowType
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
import io.reactivex.Completable
import io.reactivex.Single
import java.io.File
import kotlinx.coroutines.flow.Flow
import retrofit2.Response
import com.pocketcasts.service.api.UpNextSyncRequest as UpNextSyncRequestProtobuf

interface SyncManager : NamedSettingsCaller {

    // Account
    val isLoggedInObservable: BehaviorRelay<Boolean>
    fun isGoogleLogin(): Boolean
    fun isLoggedIn(): Boolean
    fun getLoginIdentity(): LoginIdentity?
    fun getEmail(): String?
    fun emailFlow(): Flow<String?>
    suspend fun signOut(action: suspend () -> Unit = {})

    /**
     * Exchange a Google ID token from Credential Manager for a session.
     *
     * The token must have been minted for the Auris web client ID; the server checks the audience.
     */
    suspend fun aurisSignInWithGoogle(
        idToken: String,
        signInSource: SignInSource,
        flow: OnboardingFlowType = OnboardingFlowType.Unknown,
    ): LoginResult

    /**
     * Ask the account service to email a sign-in code to [email].
     *
     * Returns normally only when the request reached the service: a rate limit or a fault throws,
     * so a caller never advances the user to the code step on an answer that sent nothing. The
     * service answers `202` even when a send limit stopped it mailing anything, so a `202` means
     * "accepted", not "delivered"; there is no failure result for an address, only for a request
     * that did not reach the service.
     */
    suspend fun aurisRequestEmailCode(email: String): CodeRequestResult

    /**
     * Exchange an emailed [code] for a session. Signing in and signing up are one operation: a new
     * address gets an account.
     *
     * On success the session is stored, so the app is signed in when this returns.
     */
    suspend fun aurisSignInWithEmailCode(
        email: String,
        code: String,
        signInSource: SignInSource,
    ): LoginResult

    suspend fun getAccessToken(account: Account): AccessToken
    fun getRefreshToken(): RefreshToken?
    suspend fun deleteAccount(): UserChangeResponse

    /**
     * [accountRoute] is the terms-hold exemption (docs/specs/accounts.md#accounts): the
     * acceptance itself, email change, account deletion. Everything else signed-in is held while
     * the account owes a terms acceptance.
     */
    suspend fun <T> getCacheTokenOrLogin(accountRoute: Boolean = false, serverCall: suspend (token: AccessToken) -> T): T

    // History
    suspend fun historySync(request: HistorySyncRequest): HistorySyncResponse
    suspend fun historyYear(year: Int, count: Boolean): HistoryYearResponse

    // Sync
    suspend fun getLastSyncAtOrThrow(): String
    suspend fun getHomeFolderOrThrow(): UserPodcastListResponse
    suspend fun getPlaylistsOrThrow(): UserPlaylistListResponse
    suspend fun getBookmarksOrThrow(): BookmarksResponse
    suspend fun getEpisodesOrThrow(request: PodcastsEpisodesRequest): EpisodesResponse
    suspend fun getPodcastEpisodes(podcastUuid: String): PodcastEpisodesResponse
    suspend fun getStarredEpisodesOrThrow(): StarredEpisodesResponse
    suspend fun createWebFeedPodcast(url: String): WebFeedCreateResponse

    suspend fun syncUpdateOrThrow(request: SyncUpdateRequest): SyncUpdateResponse

    fun episodeSyncRxCompletable(request: EpisodeSyncRequest): Completable

    // What's New
    suspend fun getWhatsNewReadMessageIds(messageIds: Collection<String>): Set<String>
    suspend fun markWhatsNewAsRead(messageIds: Collection<String>)
    suspend fun markWhatsNewAsUnread(messageIds: Collection<String>)

    // Playback
    suspend fun getPlayback2026Archetype(): Playback2026Archetype

    // Rating
    suspend fun addPodcastRating(podcastUuid: String, rate: Int): PodcastRatingResponse
    suspend fun getPodcastRating(podcastUuid: String): PodcastRatingResponse
    suspend fun getPodcastRatings(): PodcastRatingsResponse?

    suspend fun getFilters(): List<PlaylistEntity>
    suspend fun loadStats(): StatsBundle
    suspend fun upNextSync(request: UpNextSyncRequest): UpNextSyncResponse
    suspend fun upNextSyncProtobuf(request: UpNextSyncRequestProtobuf): UpNextResponse
    suspend fun getBookmarks(): List<Bookmark>
    suspend fun sendAnonymousFeedback(subject: String, inbox: String, message: String): Response<Void>
    suspend fun sendFeedback(subject: String, inbox: String, message: String): Response<Void>
}
