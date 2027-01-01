package au.com.shiftyjelly.pocketcasts.repositories.chromecast

import android.content.Context
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor

/**
 * Loads the GMS [CastContext]. A seam so tests can observe when Cast is loaded and on which
 * executor, without Google Play services on the classpath: the real loader is
 * `CastContext.getSharedInstance(context, executor)` ([CastContextLoaderImpl]).
 */
fun interface CastContextLoader {
    fun load(context: Context, executor: Executor): Task<CastContext>
}
