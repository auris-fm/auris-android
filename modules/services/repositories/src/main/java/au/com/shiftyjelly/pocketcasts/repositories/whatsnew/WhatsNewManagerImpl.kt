package au.com.shiftyjelly.pocketcasts.repositories.whatsnew

import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.di.IoDispatcher
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.servers.whatsnew.WhatsNewCatalog
import au.com.shiftyjelly.pocketcasts.servers.whatsnew.WhatsNewContent
import au.com.shiftyjelly.pocketcasts.servers.whatsnew.WhatsNewMessage
import au.com.shiftyjelly.pocketcasts.utils.featureflag.ReleaseVersion
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.rx2.asFlow
import okhttp3.CacheControl

@Singleton
class WhatsNewManagerImpl @Inject constructor(
    private val readStateStore: WhatsNewReadStateStore,
    private val settings: Settings,
    private val syncManager: SyncManager,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : WhatsNewManager {
    private val _catalog = MutableStateFlow<WhatsNewCatalog?>(null)
    override val catalog = _catalog.asStateFlow()

    override val readState: StateFlow<WhatsNewReadState> = readStateStore.state

    private val evaluatedAt = MutableStateFlow(Instant.now())

    private val appVersion by lazy { ReleaseVersion.fromString(settings.getVersion()) }

    override val feedMessages = combine(
        catalog,
        settings.cachedSubscription.flow,
        evaluatedAt,
        readState,
    ) { catalog, subscription, now, readState ->
        WhatsNewMessageFilter.of(subscription?.tier, appVersion)
            .feedMessages(catalog?.messages.orEmpty(), now)
            .filterNot { message -> message.pollId?.let(readState::hasRespondedTo) == true }
    }.distinctUntilChanged()

    override val hasUnlistedMessages = combine(
        feedMessages,
        readState,
        settings.showWhatsNewDot.flow,
    ) { messages, readState, isDotEnabled ->
        isDotEnabled && messages.any(readState::isUnlisted)
    }.distinctUntilChanged()

    override val hasUnseenMessages = combine(
        feedMessages,
        readState,
        settings.showWhatsNewDot.flow,
    ) { messages, readState, isDotEnabled ->
        isDotEnabled && messages.any(readState::isUnseen)
    }.distinctUntilChanged()

    private val syncRequests = Channel<Unit>(Channel.CONFLATED)

    private val accountGeneration = AtomicInteger()

    init {
        applicationScope.launch(ioDispatcher) {
            for (request in syncRequests) {
                performReadStateSync()
            }
        }
        applicationScope.launch {
            syncManager.isLoggedInObservable.asFlow()
                .distinctUntilChanged()
                .drop(1)
                .filter { isLoggedIn -> isLoggedIn }
                .collect { syncReadState() }
        }
    }

    override suspend fun refreshIfNeeded() = refreshCatalog(cacheControl = null)

    override suspend fun refresh() = refreshCatalog(CacheControl.FORCE_NETWORK)

    override fun markAsRead(messageIds: Collection<String>) {
        if (readStateStore.markAsRead(messageIds)) {
            syncReadState()
        }
    }

    override fun markAsUnread(messageIds: Collection<String>) {
        if (readStateStore.markAsUnread(messageIds)) {
            syncReadState()
        }
    }

    override fun markAsSeen(messageIds: Collection<String>) {
        readStateStore.markAsSeen(messageIds)
    }

    override fun markAsListed(messageIds: Collection<String>) {
        readStateStore.markAsListed(messageIds)
    }

    override suspend fun markFeedAsSeen() {
        if (!settings.showWhatsNewDot.value) return
        markAsSeen(feedMessages.first().map(WhatsNewMessage::id))
    }

    override fun markAsResponded(pollId: String) {
        readStateStore.markAsResponded(pollId)
    }

    override fun startFeed() {
        readStateStore.startFeed(Instant.now())
    }

    override fun forgetReadMessages() {
        accountGeneration.incrementAndGet()
        readStateStore.forgetReadMessages()
    }

    override fun resetReadState() = readStateStore.reset()

    override fun syncReadState() {
        syncRequests.trySend(Unit)
    }

    private val WhatsNewMessage.pollId get() = (content as? WhatsNewContent.Research)?.research?.poll?.pollId

    // What's New is served by Pocket Casts: hard off in code, whatever the
    // flags say.
    private suspend fun refreshCatalog(cacheControl: CacheControl?) {
        @Suppress("UNUSED_PARAMETER")
        val ignored = cacheControl
    }

    // What's New read state is synced to Pocket Casts: hard off in code,
    // whatever the flags say.
    private suspend fun performReadStateSync() = Unit
}
