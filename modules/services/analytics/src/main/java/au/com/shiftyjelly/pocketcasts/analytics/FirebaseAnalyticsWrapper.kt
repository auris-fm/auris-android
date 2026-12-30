package au.com.shiftyjelly.pocketcasts.analytics

import android.os.Bundle
import com.google.firebase.analytics.FirebaseAnalytics

/**
 * A wrapper around Firebase Analytics to allow for mocking as the class is final.
 */
open class FirebaseAnalyticsWrapper(private val firebaseAnalytics: FirebaseAnalytics) {
    open fun logEvent(name: String, params: Bundle?) {
        firebaseAnalytics.logEvent(name, params)
    }

    /**
     * Firebase collects its own events whenever collection is on, independent of our
     * tracker, so the preference has to be pushed to the SDK itself.
     */
    open fun setCollectionEnabled(enabled: Boolean) {
        firebaseAnalytics.setAnalyticsCollectionEnabled(enabled)
    }
}
