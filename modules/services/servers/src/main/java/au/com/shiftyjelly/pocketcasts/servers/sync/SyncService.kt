package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncRequest
import au.com.shiftyjelly.pocketcasts.models.to.HistorySyncResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.history.HistoryYearResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.history.HistoryYearSyncRequest
import com.pocketcasts.service.api.BookmarkRequest
import com.pocketcasts.service.api.BookmarksResponse
import com.pocketcasts.service.api.EpisodesResponse
import com.pocketcasts.service.api.Playback2026ArchetypeResponse
import com.pocketcasts.service.api.PodcastRatingAddRequest
import com.pocketcasts.service.api.PodcastRatingResponse
import com.pocketcasts.service.api.PodcastRatingShowRequest
import com.pocketcasts.service.api.PodcastRatingsResponse
import com.pocketcasts.service.api.PodcastsEpisodesRequest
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
import io.reactivex.Completable
import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import com.pocketcasts.service.api.UpNextSyncRequest as UpNextSyncRequestProtobuf

interface SyncService {
    @POST("/user/delete_account")
    suspend fun deleteAccount(): UserChangeResponse

    @POST("/user/named_settings/update")
    suspend fun namedSettings(@Body request: NamedSettingsRequest): NamedSettingsResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/sync/update")
    suspend fun syncUpdate(@Body request: SyncUpdateRequest): SyncUpdateResponse

    @POST("/up_next/sync")
    suspend fun upNextSync(@Body request: UpNextSyncRequest): UpNextSyncResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/up_next/sync")
    suspend fun upNextSyncProtobuf(@Body request: UpNextSyncRequestProtobuf): UpNextResponse

    @POST("/user/last_sync_at")
    suspend fun getLastSyncAt(@Body request: BasicRequest): LastSyncAtResponse

    @POST("/user/podcast/episodes")
    suspend fun getPodcastEpisodes(@Body request: PodcastEpisodesRequest): PodcastEpisodesResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/podcast/list")
    suspend fun getPodcastList(@Body request: UserPodcastListRequest): UserPodcastListResponse

    @POST("/user/playlist/list")
    suspend fun getFilterList(@Body request: BasicRequest): FilterListResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/playlist/list")
    suspend fun getPlaylists(@Body request: UserPlaylistListRequest): UserPlaylistListResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/episodes")
    suspend fun getEpisodes(@Body request: PodcastsEpisodesRequest): EpisodesResponse

    @POST("/history/sync")
    suspend fun historySync(@Body request: HistorySyncRequest): HistorySyncResponse

    @POST("/history/year")
    suspend fun historyYear(@Body request: HistoryYearSyncRequest): HistoryYearResponse

    @POST("/sync/update_episode")
    fun episodeProgressSync(@Body request: EpisodeSyncRequest): Completable

    @POST("/user/stats/summary")
    suspend fun loadStats(@Body request: StatsSummaryRequest): Map<String, Any>

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/whats_new/read_state/list")
    suspend fun getWhatsNewReadState(@Body request: UuidsRequest): UuidListResponse

    @Headers("Content-Type: application/octet-stream")
    @PUT("/user/whats_new/read")
    suspend fun markWhatsNewAsRead(@Body request: UuidsRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @PUT("/user/whats_new/unread")
    suspend fun markWhatsNewAsUnread(@Body request: UuidsRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @GET("/user/playback-2026/archetype")
    suspend fun getPlayback2026Archetype(): Playback2026ArchetypeResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/bookmark/list")
    suspend fun getBookmarkList(@Body request: BookmarkRequest): BookmarksResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/podcast_rating/add")
    suspend fun addPodcastRating(@Body request: PodcastRatingAddRequest): PodcastRatingResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/user/podcast_rating/show")
    suspend fun getPodcastRating(@Body request: PodcastRatingShowRequest): PodcastRatingResponse

    @Headers("Content-Type: application/octet-stream")
    @GET("/user/podcast_rating/list")
    suspend fun getPodcastRatings(): Response<PodcastRatingsResponse>

    @Headers("Content-Type: application/octet-stream")
    @POST("/anonymous/feedback")
    suspend fun sendAnonymousFeedback(@Body request: SupportFeedbackRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @POST("/support/feedback")
    suspend fun sendFeedback(@Body request: SupportFeedbackRequest): Response<Void>

    @Headers("Content-Type: application/octet-stream")
    @POST("/starred/list")
    suspend fun getStarredEpisodes(): StarredEpisodesResponse

    @Headers("Content-Type: application/octet-stream")
    @POST("/web-feeds/create")
    suspend fun createWebFeedPodcast(@Body request: WebFeedCreateRequest): WebFeedCreateResponse
}
