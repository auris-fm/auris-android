package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// API 34 supplies AudioManager.getCommunicationDevice(); the Robolectric default does not, and its
// absence failed these tests with NoSuchMethodError instead of exercising the classification.
@Config(sdk = [35])
class AndroidAudioRouteMonitorTest {

    @Test
    fun `a USB headset is a headset with a microphone`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_HEADSET),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_HEADSET),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `a USB adapter with a mic and a USB output is a headset with a microphone`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_DEVICE),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_DEVICE),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `a standalone USB microphone with playback on the speaker stays a speaker`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_DEVICE),
        )
        assertEquals(AudioRoute.Speaker, route)
    }

    @Test
    fun `an observed USB headset capture is a headset with a microphone`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_HEADSET),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_HEADSET),
            bluetoothScoActive = false,
            bleCommunicationDeviceSelected = false,
            captureInputType = AudioDeviceInfo.TYPE_USB_HEADSET,
            outputIsObserved = true,
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `three-point-five mm headphones plus a standalone USB mic is not a headset with a microphone`() {
        val observed = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_DEVICE),
            captureInputType = AudioDeviceInfo.TYPE_USB_DEVICE,
            outputIsObserved = true,
        )
        assertEquals(
            "no USB output on the device, so the standalone USB mic is not a headset mic",
            AudioRoute.Headset(hasMicrophone = false),
            observed,
        )
    }

    @Test
    fun `wired headset with mic`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `wired headphones without mic`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = false), route)
    }

    @Test
    fun `bluetooth sco headset with active sco is headset with mic`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
            bluetoothScoActive = true,
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `airpods a2dp with sco devices enumerated but sco inactive needs sco open`() {
        // Android enumerates TYPE_BLUETOOTH_SCO I/O for AirPods even when the SCO
        // link is off (music is on A2DP). That must NOT be treated as an already-open
        // headset mic — otherwise VoiceAsrEngine skips startBluetoothSco() and capture
        // stays on the phone bottom mic.
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            ),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
            bluetoothScoActive = false,
        )
        assertEquals(AudioRoute.BluetoothA2dpOnly, route)
    }

    @Test
    fun `airpods with active sco is headset with mic`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            ),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
            bluetoothScoActive = true,
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `bluetooth a2dp with wired headset mic input`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `bluetooth a2dp only without headset input`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.BluetoothA2dpOnly, route)
    }

    @Test
    fun `builtin speaker only`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.Speaker, route)
    }

    @Test
    fun `a2dp preferred over builtin speaker`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            ),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.BluetoothA2dpOnly, route)
    }

    @Test
    fun `wired headset preferred over a2dp`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
            ),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `unknown devices`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(-1),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.Unknown, route)
    }

    @Test
    fun `a USB output with no input is a headset candidate without a microphone`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_USB_DEVICE),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = false), route)
    }

    @Test
    fun `empty devices`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = emptyList(),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.Unknown, route)
    }

    @Test
    fun `ble headset output without a selected ble input is an acquirable candidate`() {
        // A BLE headset that has connected output but whose microphone the session has
        // not selected yet must be acquirable, not NoMic: LE Audio selection (setCommunicationDevice)
        // is what turns it into an Isolated headset.
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            inputDeviceTypes = emptyList(),
        )
        assertEquals(AudioRoute.BluetoothA2dpOnly, route)
        assertEquals(MicExposure.Exposed, route.toMicExposure())
    }

    @Test
    fun `ble headset output with a selected ble input is headset with mic`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            bleCommunicationDeviceSelected = true,
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    @Test
    fun `ble input enumerated but not selected is an acquirable candidate`() {
        // A BLE input appearing in getDevices(INPUTS) is not selection. Only
        // getCommunicationDevice() reporting the headset selects it, so an enumerated-but-
        // unselected input must still need acquisition rather than be treated as Isolated.
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            bleCommunicationDeviceSelected = false,
        )
        assertEquals(AudioRoute.BluetoothA2dpOnly, route)
        assertEquals(MicExposure.Exposed, route.toMicExposure())
    }

    @Test
    fun `ble input enumerated and selected is headset with mic`() {
        val route = AndroidAudioRouteMonitor.classifyRoute(
            outputDeviceTypes = emptyList(),
            inputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLE_HEADSET),
            bleCommunicationDeviceSelected = true,
        )
        assertEquals(AudioRoute.Headset(hasMicrophone = true), route)
    }

    // ── Additions that main's suite does not cover ─────────────────────────
    //
    // These exercise the ROUTED-OUTPUT observation and the availability/route separation. They do not
    // restate main's classification rules; main's own tests above are the authority for those.

    @Test
    fun `a playback observation refresh does not close the conversation grace window`() {
        // A spoken "pause" clears the publication inside its own 30-second grace window;
        // the re-read must update the route without marking the window privacy-closed.
        val signal = GracePeriodSignal(timeoutMs = 60_000L)
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val observer = RoutedOutputObserver()
        val monitor = AndroidAudioRouteMonitor(
            context = ctx,
            gracePeriodSignal = signal,
            routedOutputObserver = observer,
        )
        val claim = observer.observe()
        // First observation: the route reads BluetoothA2dpOnly for the first time. The window
        // was opened before the route was known — this is a real change from Unknown.
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(
            "the route itself must re-read",
            AudioRoute.BluetoothA2dpOnly,
            monitor.route.value,
        )

        // Second observation: the route does NOT change (same A2DP) — this is the pause
        // inside a spoken command's window. It must not close grace.
        signal.onWakeWordDetected()
        assertTrue("the wake must open the window", signal.isActive.value)
        val closuresBefore = signal.privacyClosureCount()
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(
            "a playback observation that leaves the route unchanged must not close grace",
            closuresBefore,
            signal.privacyClosureCount(),
        )
        assertTrue("the window must stay open", signal.isActive.value)

        // Third observation: a real route change (our playback moved to the speaker) closes
        // grace exactly like any other route change.
        claim.publishType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(
            "a real route change revealed by a playback observation closes grace",
            closuresBefore + 1,
            signal.privacyClosureCount(),
        )
        assertFalse("a privacy closure ends the window", signal.isActive.value)
    }

    @Test
    fun `a pause and a resume inside the grace window keep it open`() {
        // A pause withdraws the observation (known -> Unknown) and a resume restores it
        // (Unknown -> known). Losing or regaining the evidence is not a route change.
        val signal = GracePeriodSignal(timeoutMs = 60_000L)
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val observer = RoutedOutputObserver()
        val monitor = AndroidAudioRouteMonitor(
            context = ctx,
            gracePeriodSignal = signal,
            routedOutputObserver = observer,
        )
        val claim = observer.observe()
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(AudioRoute.BluetoothA2dpOnly, monitor.route.value)

        signal.onWakeWordDetected()
        val closuresBefore = signal.privacyClosureCount()

        // Pause: publish null -> route reads Unknown.
        claim.publishType(null)
        assertEquals(AudioRoute.Unknown, monitor.route.value)
        assertEquals(
            "a pause's known -> Unknown must not close grace",
            closuresBefore,
            signal.privacyClosureCount(),
        )
        assertTrue("the window must stay open after a pause", signal.isActive.value)

        // Resume: publish A2DP again -> Unknown -> known.
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(AudioRoute.BluetoothA2dpOnly, monitor.route.value)
        assertEquals(
            "a resume's Unknown -> known must not close grace",
            closuresBefore,
            signal.privacyClosureCount(),
        )
        assertTrue("the window must stay open after a resume", signal.isActive.value)
    }

    @Test
    fun `two concurrent refreshes end on the later observation, not a stale read`() {
        // A slow, stale read must not overwrite a fresher one: the route read and write are
        // serialized, so the read that runs second is also the one that wins. The injected
        // enumeration blocks thread 1's read AFTER readRoute() has captured current()==A2DP,
        // while thread 2 publishes Speaker. Without the lock the stale A2DP read lands last;
        // with the lock thread 2 waits, re-reads, and Speaker wins.
        val signal = GracePeriodSignal(timeoutMs = 60_000L)
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val observer = RoutedOutputObserver()
        val readEntered = java.util.concurrent.CountDownLatch(1)
        val releaseFirstRead = java.util.concurrent.CountDownLatch(1)
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        val blockedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val monitor = AndroidAudioRouteMonitor(
            context = ctx,
            gracePeriodSignal = signal,
            routedOutputObserver = observer,
            enumeratedDeviceTypes = {
                if (armed.get() && blockedOnce.compareAndSet(false, true)) {
                    readEntered.countDown()
                    releaseFirstRead.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                AndroidAudioRouteMonitor.EnumeratedDevices(
                    outputs = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
                    inputs = emptyList(),
                )
            },
        )
        val claim = observer.observe()
        // Start from a different value so thread 1's A2DP is a real change.
        claim.publishType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(AudioRoute.Speaker, monitor.route.value)

        armed.set(true)
        val first = Thread { claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) }
        first.start()
        assertTrue(readEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread { claim.publishType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) }
        second.start()
        // Wait until thread 2 has reached the contested point before releasing thread 1:
        // with the lock it is BLOCKED on routeLock; without it it has already written Speaker.
        // Releasing earlier would let thread 1 write first and thread 2 last, going green on
        // scheduling luck alone.
        val waitDeadline = System.nanoTime() + 5_000_000_000L
        while (second.state != Thread.State.BLOCKED && monitor.route.value != AudioRoute.Speaker) {
            assertTrue("thread 2 never reached the contested point", System.nanoTime() < waitDeadline)
            Thread.onSpinWait()
        }
        releaseFirstRead.countDown()
        first.join(5_000)
        second.join(5_000)

        assertEquals(
            "the later observation's read must win over the slow stale one",
            AudioRoute.Speaker,
            monitor.route.value,
        )
    }

    @Test
    fun `a live stream's routed output outranks enumeration`() {
        val signal = GracePeriodSignal()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val monitor = AndroidAudioRouteMonitor(
            context = ctx,
            gracePeriodSignal = signal,
            routedOutputObserver = publishingObserver(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
        )
        assertEquals(
            "the observed routing decides the route, not enumerated availability",
            AudioRoute.Speaker,
            monitor.route.value,
        )
    }

    @Test
    fun `an unknown routed output stays unknown rather than becoming a speaker`() {
        val signal = GracePeriodSignal()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val monitor = AndroidAudioRouteMonitor(
            context = ctx,
            gracePeriodSignal = signal,
            routedOutputObserver = publishingObserver(null),
        )
        // Nullable on purpose: a missing observation must stay missing rather than becoming a claim.
        assertTrue(
            "no routed answer reads as Unknown (got=${monitor.route.value})",
            monitor.route.value is AudioRoute.Unknown,
        )
    }

    @Test
    fun `a device change closes the window through the production route monitor`() = runBlocking {
        // The production connection the sink's privacy guard depends on: a device event reaches
        // GracePeriodSignal through the monitor's own callback, not a test-installed one.
        val signal = GracePeriodSignal(timeoutMs = 60_000L)
        val monitor = AndroidAudioRouteMonitor(ApplicationProvider.getApplicationContext(), signal)

        signal.onWakeWordDetected()
        assertTrue("the wake must open the window", signal.isActive.value)
        assertFalse("an open window is not a privacy closure", signal.isClosedByPrivacy())
        val closuresBefore = signal.privacyClosureCount()

        monitor.onDevicesChanged()

        assertTrue(
            "grace must end as the event arrives, not after the debounce",
            signal.isClosedByPrivacy(),
        )
        assertFalse("a privacy closure ends the window", signal.isActive.value)
        assertEquals(
            "the event closes grace exactly once, not once per debounce",
            closuresBefore + 1,
            signal.privacyClosureCount(),
        )
    }

    @Test
    fun `a playback routing published after the read re-publishes the route`() = runBlocking {
        // The Pixel incident: a SCO teardown read the route as Unknown, and the
        // settled fact — the playing stream's routing — came back later with no
        // platform event to announce it. The monitor must re-read the route the
        // moment the observation returns, not wait for a device callback.
        val signal = GracePeriodSignal()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val observer = RoutedOutputObserver()
        val monitor = AndroidAudioRouteMonitor(
            context = ctx,
            gracePeriodSignal = signal,
            routedOutputObserver = observer,
        )
        assertTrue(
            "no observation reads as Unknown (got=${monitor.route.value})",
            monitor.route.value is AudioRoute.Unknown,
        )

        // Merlin's exact sequence: podcast playing over A2DP; the wake word acquisition
        // opens SCO (Headset(true)); a call takes the SCO link; its teardown reads the
        // route Unknown; the device list has not changed, so no platform callback fires.
        val claim = observer.observe()
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(
            "playing over A2DP reads BluetoothA2dpOnly",
            AudioRoute.BluetoothA2dpOnly,
            monitor.route.value,
        )
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertEquals(
            "the SCO acquisition reads Headset(true)",
            AudioRoute.Headset(hasMicrophone = true),
            monitor.route.value,
        )
        // SCO teardown: the publication clears (the stream stops reporting; the claim
        // stays held, as a pause does) so the stale SCO fact must not survive.
        claim.publishType(null)
        assertEquals(
            "the SCO teardown must not leave a phantom Headset",
            AudioRoute.Unknown,
            monitor.route.value,
        )

        // The settled fact arrives with no platform event: the track's routed output
        // (still the A2DP headset) is published, and the monitor re-reads the route.
        claim.publishType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(
            "the observation's return must re-read the route off Unknown",
            AudioRoute.BluetoothA2dpOnly,
            monitor.route.value,
        )
    }

    /**
     * An observer with one live stream already publishing [type].
     *
     * Built through the production API rather than subclassed: `RoutedOutputObserver` is a final
     * `@Singleton` whose ownership token is the mechanism, so a hand-rolled stub would exercise a
     * different contract than the one production reads.
     */
    private fun publishingObserver(type: Int?): RoutedOutputObserver = RoutedOutputObserver().also { it.observe().publishType(type) }
}
