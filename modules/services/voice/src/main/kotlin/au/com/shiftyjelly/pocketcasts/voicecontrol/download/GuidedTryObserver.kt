package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The guided first try listens for its phrase's command ("Auris, pause") through
 * the normal voice pipeline: the intent executor reports every pause that
 * actually ran here, and the try's screen treats the first one as the match
 * (spec onboarding.md, guided first try: it listens, and confirms when it
 * works).
 */
@Singleton
class GuidedTryObserver @Inject constructor() {

    enum class Event { CommandMatched }

    private val flow = MutableSharedFlow<Event>(extraBufferCapacity = 8)

    /** Hot stream of matched commands, for the screen while it is collecting. */
    val events: SharedFlow<Event> = flow

    /** Called by the intent executor when a pause actually ran. */
    fun onCommandMatched() {
        flow.tryEmit(Event.CommandMatched)
    }
}
