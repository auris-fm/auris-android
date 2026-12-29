package au.com.shiftyjelly.pocketcasts.profile.accountmanager

import android.app.Service
import android.content.Intent
import android.os.IBinder
import au.com.shiftyjelly.pocketcasts.account.onboarding.OnboardingActivity
import au.com.shiftyjelly.pocketcasts.repositories.sync.PocketCastsAccountAuthenticator
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class PocketCastsAuthenticatorService : Service() {
    @Inject lateinit var syncManager: SyncManager

    private var authenticator: PocketCastsAccountAuthenticator? = null

    override fun onCreate() {
        super.onCreate()
        // The password sign-in activity is gone; the system account-add flow lands on the
        // emailed-code onboarding instead.
        authenticator = PocketCastsAccountAuthenticator(this, syncManager, OnboardingActivity::class.java)
    }

    override fun onDestroy() {
        super.onDestroy()
        authenticator = null
    }

    override fun onBind(intent: Intent?): IBinder? {
        return authenticator?.iBinder
    }
}
