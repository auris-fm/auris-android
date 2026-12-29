package au.com.shiftyjelly.pocketcasts.repositories.transcript

import android.content.Context
import androidx.collection.LruCache
import au.com.shiftyjelly.pocketcasts.analytics.AnalyticsTracker
import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.models.db.dao.TranscriptDao
import au.com.shiftyjelly.pocketcasts.models.to.ChapterOrigin
import au.com.shiftyjelly.pocketcasts.models.to.DbChapter
import au.com.shiftyjelly.pocketcasts.models.to.Transcript
import au.com.shiftyjelly.pocketcasts.models.to.TranscriptType
import au.com.shiftyjelly.pocketcasts.repositories.podcast.ChapterManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.EpisodeManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.GeneratedChaptersAvailability
import au.com.shiftyjelly.pocketcasts.servers.podcast.TranscriptService
import au.com.shiftyjelly.pocketcasts.utils.Network
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.GeneratedChaptersDownloadTriggerType
import com.automattic.eventhorizon.GeneratedChaptersFileDownloadedEvent
import com.automattic.eventhorizon.GeneratedChaptersFileType
import com.squareup.moshi.Moshi
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import timber.log.Timber
import au.com.shiftyjelly.pocketcasts.models.entity.Transcript as DbTranscript

@Singleton
class TranscriptManagerImpl @Inject constructor(
    private val transcriptDao: TranscriptDao,
    private val transcriptService: TranscriptService,
    private val episodeManager: EpisodeManager,
    private val chapterManager: ChapterManager,
    @ApplicationScope private val applicationScope: CoroutineScope,
    generatedChaptersAvailability: GeneratedChaptersAvailability,
    moshi: Moshi,
    private val parsers: Map<TranscriptType, @JvmSuppressWildcards TranscriptParser>,
    private val eventHorizon: EventHorizon,
    @ApplicationContext private val context: Context,
) : TranscriptManager {
    private val transcriptUrlBlacklist = ConcurrentHashMap<String, String>()
    private val lruCache = LruCache<String, Transcript>(maxSize = 20)

    override fun observeIsTranscriptAvailable(episodeUuid: String): Flow<Boolean> {
        return transcriptDao.observeTranscripts(episodeUuid).map { it.isNotEmpty() }
    }

    override fun observeIsGeneratedTranscriptAvailable(episodeUuid: String): Flow<Boolean> {
        // Generated transcripts come only from Pocket Casts: hard off in code.
        return flowOf(false)
    }

    override suspend fun loadTranscript(
        episodeUuid: String,
    ): Transcript? {
        val transcript = lruCache[episodeUuid] ?: findAndCacheTranscript(episodeUuid)

        val message = if (transcript != null) {
            "Transcript loaded for episode $episodeUuid: ${transcript.type} ${transcript.url}"
        } else {
            "Couldn't load transcript for episode $episodeUuid"
        }
        Timber.tag("Transcripts").d(message)

        return transcript
    }

    override suspend fun loadGeneratedTranscript(episodeUuid: String): Transcript.Text? {
        // Generated transcripts come only from Pocket Casts: hard off in code,
        // no flag, remote or local, can load one.
        return null
    }

    private suspend fun findAndCacheTranscript(episodeUuid: String): Transcript? {
        val transcript = loadLocalTranscripts(episodeUuid)
            .asFlow()
            .mapNotNull(::associateWithParser)
            .mapNotNull(::readTranscript)
            .firstOrNull()
        if (transcript != null) {
            lruCache.put(episodeUuid, transcript)
        }
        return transcript
    }

    private suspend fun loadLocalTranscripts(episodeUuid: String): List<DbTranscript> {
        // When we request to load transcripts the URLs might still not be processed from the show notes.
        // Setting an arbitriarly large timeout allows us to wait for show notes to be processed.
        // In the worst case scenario transcripts won't be available for the first time if show notes haven't
        // been processed in time.
        val availableTranscripts = withTimeoutOrNull(1.minutes) {
            transcriptDao.observeTranscripts(episodeUuid)
                .filter { it.isNotEmpty() }
                .firstOrNull()
        }
        return availableTranscripts
            // Generated transcripts come only from Pocket Casts: hard off in
            // code, so cached ones never load and never fetch.
            ?.filterNot { it.isGenerated }
            ?.filter { it.url !in transcriptUrlBlacklist[episodeUuid].orEmpty() }
            ?.sortedWith(TranscriptsComparator)
            .orEmpty()
    }

    private fun associateWithParser(transcript: DbTranscript): Pair<TranscriptParser, DbTranscript>? {
        val parser = TranscriptType.fromMimeType(transcript.type)?.let(parsers::get)
        if (parser == null) {
            transcriptUrlBlacklist.put(transcript.episodeUuid, transcript.url)
        }
        return parser?.let { it to transcript }
    }

    private suspend fun readTranscript(parserWithTranscript: Pair<TranscriptParser, DbTranscript>): Transcript? {
        val (parser, transcript) = parserWithTranscript
        val podcastUuid = episodeManager.findByUuid(transcript.episodeUuid)?.podcastUuid

        return runCatching { transcriptService.getTranscriptOrThrow(transcript.url) }
            .recoverCatching { transcriptService.getTranscriptOrThrow(transcript.url, CacheControl.FORCE_CACHE) }
            .mapCatching { body ->
                val transcriptEntries = withContext(Dispatchers.Default) {
                    val entries = body.use { parser.parse(it.source()) }.getOrThrow()
                    entries.sanitize()
                }
                Transcript.Text(
                    entries = transcriptEntries,
                    type = parser.type,
                    url = transcript.url,
                    isGenerated = transcript.isGenerated,
                    episodeUuid = transcript.episodeUuid,
                    podcastUuid = podcastUuid,
                )
            }
            .recoverCatching { error ->
                if (error is HtmlParser.ScriptDetectedException) {
                    Transcript.Web(
                        url = transcript.url,
                        isGenerated = transcript.isGenerated,
                        episodeUuid = transcript.episodeUuid,
                        podcastUuid = podcastUuid,
                    )
                } else {
                    throw error
                }
            }
            .onFailure { error ->
                if (error is CancellationException) {
                    throw error
                } else {
                    LogBuffer.e("Transcripts", error, "Failed to load transcript ${transcript.url} for episode ${transcript.episodeUuid}")
                    transcriptUrlBlacklist.put(transcript.episodeUuid, transcript.url)
                }
            }
            .getOrNull()
    }

    override suspend fun loadGeneratedChapters(episodeUuid: String): GeneratedChaptersResult {
        // Generated chapters come only from Pocket Casts: hard off in code.
        return GeneratedChaptersResult.Unavailable
    }

    override fun resetInvalidTranscripts(
        episodeUuid: String,
    ) {
        transcriptUrlBlacklist.remove(episodeUuid)
    }
}

private val FAILED_GENERATED_CHAPTERS_REUSE = 3.seconds

internal val TranscriptsComparator = compareBy<DbTranscript>(
    { it.isGenerated },
    { TranscriptType.fromMimeType(it.type).priority },
)

private val TranscriptType?.priority
    get() = when (this) {
        TranscriptType.Vtt -> 0
        TranscriptType.Json -> 1
        TranscriptType.Srt -> 2
        TranscriptType.Html -> 3
        null -> Int.MAX_VALUE
    }
