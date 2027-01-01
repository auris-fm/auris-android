package au.com.shiftyjelly.pocketcasts.repositories.chromecast

import android.content.Context
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton

/** The real loader: GMS's [CastContext.getSharedInstance] with the caller's result executor. */
@Singleton
class CastContextLoaderImpl @Inject constructor() : CastContextLoader {
    override fun load(context: Context, executor: Executor): Task<CastContext> {
        return CastContext.getSharedInstance(context, executor)
    }
}
