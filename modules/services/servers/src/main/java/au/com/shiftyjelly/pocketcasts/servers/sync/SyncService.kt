package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncRequest
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailCodeRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisEmailSignInRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisGoogleSignInRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisRefreshRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession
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
import com.pocketcasts.service.api.BookmarkRequest
import com.pocketcasts.service.api.BookmarksResponse
import com.pocketcasts.service.api.EpisodesResponse
import com.pocketcasts.service.api.Playback2026ArchetypeResponse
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
import com.pocketcasts.service.api.UserPlaylistListRequest
import com.pocketcasts.service.api.UserPlaylistListResponse
import com.pocketcasts.service.api.UserPodcastListRequest
import com.pocketcasts.service.api.UserPodcastListResponse
import com.pocketcasts.service.api.UuidListResponse
import com.pocketcasts.service.api.UuidsRequest
import com.pocketcasts.service.api.WebFeedCreateRequest
import com.pocketcasts.service.api.WebFeedCreateResponse
import com.pocketcasts.service.api.WinbackResponse
import io.reactivex.Completable
import io.reactivex.Single
import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Url
import com.pocketcasts.service.api.UpNextSyncRequest as UpNextSyncRequestProtobuf

interface SyncService {
    @POST("/user/login_pocket_casts")
    suspend fun loginPocketCasts(@Body request: LoginPocketCastsRequest): LoginTokenResponse

    @POST("/user/login_google")
    suspend fun loginGoogle(@Body request: LoginGoogleRequest): LoginTokenResponse

    @POST("/user/token")
    suspend fun loginToken(@Body request: LoginTokenRequest): LoginTokenResponse

    @POST("/device/authorize")
    suspend fun deviceAuthorize(@Body request: DeviceAuthorizeRequest): DeviceAuthorizeResponse

    @POST("/user/token")
    suspend fun deviceToken(@Body request: DeviceTokenRequest): DeviceTokenResponse

    @POST("/device/approve")
    suspend fun deviceApprove( @Body request: DeviceApproveRequest)

    @POST("/user/register_pocket_casts")
    suspend fun register(@Body request: RegisterRequest): LoginTokenResponse

    @POST("/user/forgot_password")
    suspend fun forgotPassword(@Body request: ForgotPasswordRequest): ForgotPasswordResponse

    @POST("/user/exchange_sonos")
    suspend fun exchangeSonos(): ExchangeSonosResponse

    @POST("/user/change_email")
    suspend fun emailChange( @Body request: EmailChangeRequest): UserChangeResponse

    @POST("/user/delete_account")
    suspend fun deleteAccount(): UserChangeResponse

    @POST("/user/update_password")
    suspend fun updatePassword( @Body request: UpdatePasswordRequest): LoginTokenResponse

    @POST("/user/named_settings/update")
    suspend fun namedSettings( @Body request: NamedSettingsRequest): NamedSettingsResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/sync/update")
    suspend fun syncUpdate( @Body request: SyncUpdateRequest): SyncUpdateResponse

    @POST("/up_next/sync")
    suspend fun upNextSync( @Body request: UpNextSyncRequest): UpNextSyncResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/up_next/sync")
    suspend fun upNextSyncProtobuf( @Body request: UpNextSyncRequestProtobuf): UpNextResponse

    @POST("/user/last_sync_at")
    suspend fun getLastSyncAt( @Body request: BasicRequest): LastSyncAtResponse

    @POST("/user/podcast/episodes")
    suspend fun getPodcastEpisodes( @Body request: PodcastEpisodesRequest): PodcastEpisodesResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/podcast/list")
    suspend fun getPodcastList( @Body request: UserPodcastListRequest): UserPodcastListResponse

    @POST("/user/playlist/list")
    suspend fun getFilterList( @Body request: BasicRequest): FilterListResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/playlist/list")
    suspend fun getPlaylists( @Body request: UserPlaylistListRequest): UserPlaylistListResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/episodes")
    suspend fun getEpisodes( @Body request: PodcastsEpisodesRequest): EpisodesResponse

    @POST("/history/sync")
    suspend fun historySync( @Body request: HistorySyncRequest): HistorySyncResponse

    @POST("/history/year")
    suspend fun historyYear( @Body request: HistoryYearSyncRequest): HistoryYearResponse

    @POST("/sync/update_episode")
    fun episodeProgressSync( @Body request: EpisodeSyncRequest): Completable

    @GET("/subscription/status")
    suspend fun subscriptionStatus(): SubscriptionStatusResponse

    @POST("/subscription/purchase/android")
    suspend fun subscriptionPurchase( @Body request: SubscriptionPurchaseRequest): SubscriptionStatusResponse

    @GET("/files")
    suspend fun getFiles(): Response<FilesResponse>

    @POST("/files")
    suspend fun postFiles( @Body body: FilePostBody): Response<Void>

    @POST("/files/upload/request")
    suspend fun getFileUploadUrl( @Body body: FileUploadData): FileUploadResponse

    @POST("/files/upload/image")
    suspend fun getFileImageUploadUrl( @Body body: FileImageUploadData): FileUrlResponse

    @PUT
    suspend fun uploadFile(@Url url: String, @Body requestBody: RequestBody): Response<Void>

    @GET("/files/upload/status/{uuid}")
    suspend fun getFileUploadStatus( @Path("uuid") uuid: String): FileUploadStatusResponse

    @DELETE("/files/{uuid}")
    suspend fun deleteFile( @Path("uuid") uuid: String): Response<Void>

    @DELETE("/files/image/{uuid}")
    suspend fun deleteImageFile( @Path("uuid") uuid: String): Response<Void>

    @GET("/files/{uuid}")
    suspend fun getFile( @Path("uuid") uuid: String): Response<ServerFile>

    @Headers("Cache-Control: no-store")
    @GET("/files/play/{uuid}")
    suspend fun getFilePlaybackUrl( @Path("uuid") uuid: String): FileUrlResponse

    @POST("/user/stats/summary")
    suspend fun loadStats( @Body request: StatsSummaryRequest): Map<String, Any>

    @GET("/files/usage")
    suspend fun getFilesUsage(): FileAccount

    @POST("/subscription/promo/redeem")
    fun redeemPromoCode( @Body request: PromoCodeRequest): Single<PromoCodeResponse>

    @POST("/subscription/promo/validate")
    fun validatePromoCode(@Body request: PromoCodeRequest): Single<PromoCodeResponse>

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/whats_new/read_state/list")
    suspend fun getWhatsNewReadState( @Body request: UuidsRequest): UuidListResponse

    @Headers("Content-Type: application/octet-stream")
    @PUT("/user/whats_new/read")
    suspend fun markWhatsNewAsRead( @Body request: UuidsRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @PUT("/user/whats_new/unread")
    suspend fun markWhatsNewAsUnread( @Body request: UuidsRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @GET("/user/playback-2026/archetype")
    suspend fun getPlayback2026Archetype(): Playback2026ArchetypeResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/bookmark/list")
    suspend fun getBookmarkList( @Body request: BookmarkRequest): BookmarksResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/podcast_rating/add")
    suspend fun addPodcastRating( @Body request: PodcastRatingAddRequest): PodcastRatingResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/podcast_rating/show")
    suspend fun getPodcastRating( @Body request: PodcastRatingShowRequest): PodcastRatingResponse

    @Headers("Content-Type: application/octet-stream")
    @GET("/user/podcast_rating/list")
    suspend fun getPodcastRatings(): Response<PodcastRatingsResponse>

    @Headers("Content-Type: application/octet-stream")
    @POST("/anonymous/feedback")
    suspend fun sendAnonymousFeedback(@Body request: SupportFeedbackRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @POST("/support/feedback")
    suspend fun sendFeedback( @Body request: SupportFeedbackRequest): Response<Void>

    // Referral
    @Headers("Content-Type: application/octet-stream")
    @GET("/referrals/code")
    suspend fun getReferralCode(): Response<ReferralCodeResponse>

    @Headers("Content-Type: application/octet-stream")
    @GET("/referrals/winback_offers?platform=android")
    suspend fun getWinbackOffer(): Response<WinbackResponse>

    @Headers("Content-Type: application/octet-stream")
    @GET("/referrals/validate")
    suspend fun validateReferralCode( @Query("code") code: String): Response<ReferralValidationResponse>

    @Headers("Content-Type: application/octet-stream")
    @POST("/referrals/redeem")
    suspend fun redeemReferralCode( @Body request: ReferralRedemptionRequest): Response<ReferralRedemptionResponse>

    @Headers("Content-Type: application/octet-stream")
    @POST("/starred/list")
    suspend fun getStarredEpisodes(): StarredEpisodesResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/web-feeds/create")
    suspend fun createWebFeedPodcast( @Body request: WebFeedCreateRequest): WebFeedCreateResponse
}
