package au.com.shiftyjelly.pocketcasts.repositories.di

import android.content.Context
import au.com.shiftyjelly.pocketcasts.payment.FakePaymentDataSource
import au.com.shiftyjelly.pocketcasts.repositories.BuildConfig
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

// The release applicationId gate decides billing: a release build MUST get the
// real Play billing source. Upstream 8.26's `switchable` source inside the gate
// consults MockBillingSettings, which only treats `au.com.shiftyjelly.pocketcasts`
// as a Play package -- on `fm.auris` the mock would be forced on and nobody could
// buy or renew.
class RepositoryProviderModulePaymentSourceTest {

    @Test
    fun `a release-app-id build gets the REAL billing source`() {
        val context = mock<Context> { on { packageName } doReturn BuildConfig.RELEASE_APPLICATION_ID }
        val source = RepositoryProviderModule().providePaymentDataSource(context, emptySet())

        // BillingPaymentDataSource is internal to the payment module; assert on its name.
        assertTrue(
            "a release build must use the real billing source, got ${source::class.java.simpleName}",
            source::class.java.simpleName == "BillingPaymentDataSource",
        )
    }

    @Test
    fun `a debug-suffix build gets the fake source`() {
        val context = mock<Context> { on { packageName } doReturn BuildConfig.RELEASE_APPLICATION_ID + ".debug" }
        val source = RepositoryProviderModule().providePaymentDataSource(context, emptySet())

        assertTrue(
            "variant builds must use the fake source, got ${source::class.java.simpleName}",
            source is FakePaymentDataSource,
        )
    }
}
