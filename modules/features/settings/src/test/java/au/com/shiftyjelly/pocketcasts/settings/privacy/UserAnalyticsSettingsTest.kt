package au.com.shiftyjelly.pocketcasts.settings.privacy

import au.com.shiftyjelly.pocketcasts.analytics.AnalyticsController
import au.com.shiftyjelly.pocketcasts.preferences.ReadWriteSetting
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import com.automattic.eventhorizon.EventHorizon
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

class UserAnalyticsSettingsTest {
    private val collectAnalytics = FakeSetting(false)
    private val analyticsController = mock<AnalyticsController>()

    private val settings = UserAnalyticsSettings(
        settings = mock<Settings> { on { collectAnalytics } doReturn this@UserAnalyticsSettingsTest.collectAnalytics },
        eventHorizon = mock<EventHorizon>(),
        analyticsController = analyticsController,
    )

    @Test
    fun `turning usage analytics on applies it to the SDK right away`() {
        settings.updateAnalyticsSetting(true)

        assertTrue("the preference must be stored", collectAnalytics.value)
        verify(analyticsController).refreshMetadata()
    }

    @Test
    fun `turning usage analytics off applies it to the SDK right away`() {
        settings.updateAnalyticsSetting(false)

        verify(analyticsController).refreshMetadata()
    }
}

private class FakeSetting(initialValue: Boolean) : ReadWriteSetting<Boolean> {
    private val stateFlow = MutableStateFlow(initialValue)

    override val value: Boolean
        get() = stateFlow.value

    override val flow: StateFlow<Boolean>
        get() = stateFlow

    override fun set(value: Boolean, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) {
        stateFlow.value = value
    }

    override fun getSyncValue(lastSyncTime: Instant): Boolean? = value
}
