package au.com.shiftyjelly.pocketcasts.repositories.playback

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.EpisodeReferenceEligibility
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintPcmTap
import au.com.shiftyjelly.pocketcasts.repositories.podcast.UserEpisodeManager
import au.com.shiftyjelly.pocketcasts.repositories.stats.PlaybackStatsCollector
import au.com.shiftyjelly.pocketcasts.repositories.user.StatsManager
import au.com.shiftyjelly.pocketcasts.utils.fingerprint.FingerprintDecodePolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

class PlayerFactoryImpl @Inject constructor(
    private val settings: Settings,
    private val statsManager: StatsManager,
    private val playbackStatsCollector: PlaybackStatsCollector,
    private val dataSourceFactory: ExoPlayerDataSourceFactory,
    private val fingerprintPcmTap: FingerprintPcmTap,
<<<<<<< HEAD
    private val episodeReferenceEligibility: EpisodeReferenceEligibility,
=======
    private val userEpisodeManager: UserEpisodeManager,
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
    private val fingerprintDecodePolicy: FingerprintDecodePolicy,
    @ApplicationContext private val context: Context,
) : PlayerFactory {

    override fun createCastPlayer(onPlayerEvent: (Player, PlayerEvent) -> Unit): Player {
        return CastPlayer(
            playbackStatsCollector = playbackStatsCollector,
            userEpisodeManager = userEpisodeManager,
            onPlayerEvent = onPlayerEvent,
        )
    }

    override fun createSimplePlayer(
        onPlayerEvent: (Player, PlayerEvent) -> Unit,
        startVolume: () -> Float,
    ): Player {
        return SimplePlayer(
            settings = settings,
            statsManager = statsManager,
            playbackStatsCollector = playbackStatsCollector,
            context = context,
            dataSourceFactory = dataSourceFactory,
            fingerprintPcmTap = fingerprintPcmTap,
<<<<<<< HEAD
            episodeReferenceEligibility = episodeReferenceEligibility,
=======
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
            fingerprintDecodePolicy = fingerprintDecodePolicy,
            onPlayerEvent = onPlayerEvent,
            startVolume = startVolume,
        )
    }
}
