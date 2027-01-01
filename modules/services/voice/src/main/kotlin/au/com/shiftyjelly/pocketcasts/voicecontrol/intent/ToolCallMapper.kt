package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import javax.inject.Inject
import javax.inject.Singleton

// Adjust delta magnitude bound (recognition-pipeline.md "Slot extraction"), a second safety net behind extraction.
private const val VOLUME_DELTA_BOUND = 100.0
private const val SPEED_DELTA_BOUND = 4.5

@Singleton
class ToolCallMapper @Inject constructor() {

    fun map(call: ToolCall): VoiceIntent? {
        if (call.name == "no_match") return null
        return when (call.name) {
            "playback" -> mapPlayback(call.action, call)
            "effects" -> mapEffects(call.action, call)
            "volume" -> mapVolume(call.action, call)
            "sleep" -> mapSleep(call.action, call)
            "chapter" -> mapChapter(call.action, call)
            "bookmark" -> mapBookmark(call.action, call)
            "queue" -> mapQueue(call.action, call)
            "playback_query" -> mapPlaybackQuery(call.action)
            "stats_query" -> mapStatsQuery(call.action, call)
            "cloud_route" -> mapCloudRoute(call.action, call)
            else -> null
        }
    }

    private fun mapPlayback(action: String, call: ToolCall): VoiceIntent.Playback? = when (action) {
        "pause" -> VoiceIntent.Playback.Pause

        "resume" -> VoiceIntent.Playback.Resume

        "seek_relative" -> {
            // deltaSeconds: null when the request stated no amount — the sink
            // applies its own interval in direction. The direction comes from
            // the tool call params (extracted by SlotExtractor).
            val seconds = call.intParam("delta_seconds")
            val direction = call.params["direction"] as? String
            // With no amount the direction must be readable, not defaulted:
            // executing anything else falls to the forward branch and a
            // backward request whose direction word was unread (or a stray
            // model-authored value like "back" or "") skips the wrong way —
            // refuse, so the call defers to the cloud.
            if (seconds == null && direction != "forward" && direction != "backward") return null
            VoiceIntent.Playback.SeekRelative(seconds, direction)
        }

        "seek_to" -> {
            val seconds = call.intParam("position_seconds") ?: return null
            VoiceIntent.Playback.SeekAbsolute(seconds)
        }

        "next_episode" -> VoiceIntent.Playback.NextEpisode

        else -> null
    }

    private fun mapEffects(action: String, call: ToolCall): VoiceIntent.Effects? = when (action) {
        "set_speed" -> {
            val speed = call.doubleParam("speed") ?: return null
            VoiceIntent.Effects.SetSpeed(speed)
        }

        "adjust_speed" -> {
            // delta carries the direction; zero carries neither direction nor magnitude,
            // so it is a slot failure — never a no-op reaching the sink.
            val delta = call.doubleParam("delta")?.takeIf { it != 0.0 } ?: return null
            // Finite check: NaN fails every comparison and would slip past the bound.
            if (!delta.isFinite() || kotlin.math.abs(delta) > SPEED_DELTA_BOUND) return null
            VoiceIntent.Effects.AdjustSpeed(delta)
        }

        "set_trim_mode" -> {
            val mode = call.stringParam("mode") ?: return null
            VoiceIntent.Effects.SetTrimMode(mode)
        }

        "set_volume_boost" -> {
            val enabled = call.boolParam("enabled") ?: return null
            VoiceIntent.Effects.SetVolumeBoost(enabled)
        }

        // `query_effects` is the name Android shipped to the on-device model before it was
        // aligned with the canonical schema. The model's vocabulary lives in its weights, not in
        // anything this repo controls, so a build whose model emits the old name would silently
        // stop routing "what effects are on?". Accepting both costs nothing: the published name is
        // derived from the INTENT, so either spelling still reports `effects.query`.
        "query", "query_effects" -> VoiceIntent.Effects.QueryEffects

        else -> null
    }

    private fun mapVolume(action: String, call: ToolCall): VoiceIntent.Volume? = when (action) {
        "set_volume" -> {
            val volume = call.intParam("volume") ?: return null
            VoiceIntent.Volume.SetVolume(volume)
        }

        "adjust_volume" -> {
            // Zero check on the RAW number: intParam truncates, so a fractional 0.5 would
            // otherwise read as a literal zero and be refused as a no-op. Volume integrality
            // is validated BEFORE conversion: a fractional volume delta is refused, never
            // truncated into a silent zero.
            val raw = call.doubleParam("delta")?.takeIf { it != 0.0 } ?: return null
            if (raw != raw.toLong().toDouble()) return null
            // Shared delta limit applied to the final executable value, BEFORE Int narrowing:
            // a produced 4294967297 must never narrow into a saturated executable integer.
            if (kotlin.math.abs(raw) > VOLUME_DELTA_BOUND) return null
            VoiceIntent.Volume.AdjustVolume(raw.toInt())
        }

        "query" -> VoiceIntent.Volume.Query

        else -> null
    }

    private fun mapSleep(action: String, call: ToolCall): VoiceIntent.Sleep? = when (action) {
        "set" -> {
            val minutes = call.intParam("minutes") ?: return null
            VoiceIntent.Sleep.Set(minutes)
        }

        "end_of_episode" -> VoiceIntent.Sleep.EndOfEpisode

        "end_of_chapter" -> VoiceIntent.Sleep.EndOfChapter

        "add_time" -> {
            val minutes = call.intParam("minutes") ?: return null
            VoiceIntent.Sleep.AddTime(minutes)
        }

        "cancel" -> VoiceIntent.Sleep.Cancel

        "query" -> VoiceIntent.Sleep.QuerySleep

        else -> null
    }

    private fun mapChapter(action: String, call: ToolCall): VoiceIntent.Chapter? = when (action) {
        "next" -> VoiceIntent.Chapter.NextChapter

        "previous" -> VoiceIntent.Chapter.PreviousChapter

        "by_index" -> {
            val index = call.intParam("index") ?: return null
            VoiceIntent.Chapter.ByIndex(index)
        }

        "by_title" -> {
            val query = call.stringParam("query") ?: return null
            VoiceIntent.Chapter.ByTitle(query)
        }

        "open_link" -> {
            call.intParam("index")?.let { return VoiceIntent.Chapter.OpenLink(it) }
            // Schema allows query when the speaker names the chapter; route as by_title.
            val query = call.stringParam("query") ?: return null
            VoiceIntent.Chapter.ByTitle(query)
        }

        "query_list" -> VoiceIntent.Chapter.QueryList

        "query_current" -> VoiceIntent.Chapter.QueryCurrent

        "query_count" -> VoiceIntent.Chapter.QueryCount

        "query_next" -> VoiceIntent.Chapter.QueryNext

        else -> null
    }

    private fun mapBookmark(action: String, call: ToolCall): VoiceIntent.Bookmark? = when (action) {
        "add" -> VoiceIntent.Bookmark.Add(call.stringParam("title"))

        "rename" -> {
            val ref = call.stringParam("ref") ?: return null
            val title = call.stringParam("title") ?: return null
            VoiceIntent.Bookmark.Rename(ref, title)
        }

        "play" -> {
            val ref = call.stringParam("ref") ?: return null
            VoiceIntent.Bookmark.Play(ref)
        }

        "delete" -> {
            val ref = call.stringParam("ref") ?: return null
            VoiceIntent.Bookmark.Delete(ref)
        }

        "delete_all" -> VoiceIntent.Bookmark.DeleteAll

        "query_list" -> VoiceIntent.Bookmark.QueryBookmarkList

        "query_count" -> VoiceIntent.Bookmark.QueryBookmarkCount

        "query_nearby" -> VoiceIntent.Bookmark.QueryNearby

        else -> null
    }

    private fun mapQueue(action: String, call: ToolCall): VoiceIntent.Queue? = when (action) {
        "add_top" -> VoiceIntent.Queue.AddTop(call.stringParam("episode"))

        "add_bottom" -> VoiceIntent.Queue.AddBottom(call.stringParam("episode"))

        "remove" -> {
            val episode = call.stringParam("episode") ?: return null
            VoiceIntent.Queue.Remove(episode)
        }

        "move_to_top" -> {
            val episode = call.stringParam("episode") ?: return null
            VoiceIntent.Queue.MoveToTop(episode)
        }

        "move_to_bottom" -> {
            val episode = call.stringParam("episode") ?: return null
            VoiceIntent.Queue.MoveToBottom(episode)
        }

        "clear" -> VoiceIntent.Queue.Clear

        "remove_by_podcast" -> {
            val podcast = call.stringParam("podcast") ?: return null
            VoiceIntent.Queue.RemoveByPodcast(podcast)
        }

        "sort" -> {
            val order = call.stringParam("sort_order") ?: return null
            VoiceIntent.Queue.Sort(order)
        }

        "query_contents" -> VoiceIntent.Queue.QueryContents

        "query_next" -> VoiceIntent.Queue.QueryQueueNext

        "query_length" -> VoiceIntent.Queue.QueryLength

        "query_is_queued" -> {
            val episode = call.stringParam("episode") ?: return null
            VoiceIntent.Queue.QueryIsQueued(episode)
        }

        else -> null
    }

    private fun mapPlaybackQuery(action: String): VoiceIntent.PlaybackQuery? = when (action) {
        "whats_playing" -> VoiceIntent.PlaybackQuery.WhatsPlaying
        "position" -> VoiceIntent.PlaybackQuery.Position
        "time_remaining" -> VoiceIntent.PlaybackQuery.TimeRemaining
        "current_podcast" -> VoiceIntent.PlaybackQuery.CurrentPodcast
        "episode_duration" -> VoiceIntent.PlaybackQuery.EpisodeDuration
        "publish_date" -> VoiceIntent.PlaybackQuery.PublishDate
        "episode_description" -> VoiceIntent.PlaybackQuery.EpisodeDescription
        "download_status" -> VoiceIntent.PlaybackQuery.DownloadStatus
        "episode_title" -> VoiceIntent.PlaybackQuery.EpisodeTitle
        else -> null
    }

    private fun mapStatsQuery(action: String, call: ToolCall): VoiceIntent.StatsQuery? = when (action) {
        "listening_time" -> VoiceIntent.StatsQuery.ListeningTime(call.stringParam("period"))
        "top_podcasts" -> VoiceIntent.StatsQuery.TopPodcasts(call.stringParam("period"))
        "episodes_finished" -> VoiceIntent.StatsQuery.EpisodesFinished(call.stringParam("period"))
        "listening_streak" -> VoiceIntent.StatsQuery.ListeningStreak
        "subscription_count" -> VoiceIntent.StatsQuery.SubscriptionCount
        "unplayed_total" -> VoiceIntent.StatsQuery.UnplayedTotal
        "download_stats" -> VoiceIntent.StatsQuery.DownloadStats
        "new_episodes" -> VoiceIntent.StatsQuery.NewEpisodes(call.stringParam("timeframe"))
        "time_since_last_listen" -> VoiceIntent.StatsQuery.TimeSinceLastListen
        else -> null
    }

    private fun mapCloudRoute(action: String, call: ToolCall): VoiceIntent.CloudRoute? {
        if (action != "route") return null
        val request = call.stringParam("request") ?: return null
        return VoiceIntent.CloudRoute(request)
    }
}
