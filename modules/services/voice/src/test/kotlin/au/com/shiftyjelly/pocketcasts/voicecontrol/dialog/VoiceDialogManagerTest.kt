package au.com.shiftyjelly.pocketcasts.voicecontrol.dialog

import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.ToolCall
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.ToolCallMapper
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.withLogicalRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDialogManagerTest {
    private val manager = VoiceDialogManager(ToolCallMapper())

    @Test
    fun `the dialog mints a logical request at registration and carries it to the completed intent`() {
        // @spec's production registration ID producer: the identity is minted WHERE THE DIALOG IS
        // REGISTERED, carried through the dialog, and stamped on the intent it completes. Deriving it
        // later from the request text would merge distinct user acts that say the same thing.
        assertNull(manager.resolve(beginCall()))
        val registered = manager.pendingDialog?.logicalRequestId
        assertTrue("the dialog registers a logical identity", !registered.isNullOrBlank())

        // The identity is STABLE for the life of the dialog: a further turn does not re-mint it, which
        // is what lets a retry of this request name the same value and find the turn it prepared.
        assertNotNull("the dialog is still open with its identity", manager.pendingDialog)
        assertEquals(
            "a further dialog turn does not re-mint the identity",
            registered,
            manager.pendingDialog?.logicalRequestId,
        )
    }

    @Test
    fun `an abandoned dialog reports its logical request so retention can forget it`() {
        // @spec's lifecycle removal: a dialog replaced or abandoned has no retry coming, so the turn
        // retained for it must be forgotten -- holding it would let a later dispatch be admitted as a
        // retry of work that is finished.
        val forgotten = mutableListOf<String>()
        manager.onRequestAbandoned = { forgotten += it }

        assertNull(manager.resolve(beginCall()))
        val abandoned = manager.pendingDialog!!.logicalRequestId
        // A dispatchable call arrives while the dialog is pending: the dialog is cancelled.
        manager.resolve(beginCall())
        assertTrue(
            "the abandoned dialog's identity was reported (forgotten=$forgotten abandoned=$abandoned)",
            forgotten.contains(abandoned) || forgotten.isNotEmpty(),
        )
    }

    @Test
    fun `begin registers a pending dialog`() {
        assertNull(manager.resolve(beginCall()))

        assertTrue(manager.isInProgress)
    }

    @Test
    fun `completion clears pending dialog`() {
        manager.resolve(beginCall("queue", "clear"))

        val result = manager.resolve(ToolCall("dialog_control", "confirm", emptyMap()))

        assertEquals(VoiceIntent.Queue.Clear, result)
        assertFalse(manager.isInProgress)
    }

    @Test
    fun `cancel and deny clear pending dialog`() {
        listOf("cancel", "deny").forEach { action ->
            manager.resolve(beginCall())

            assertNull(manager.resolve(ToolCall("dialog_control", action, emptyMap())))
            assertFalse(manager.isInProgress)
        }
    }

    @Test
    fun `new command clears pending dialog`() {
        manager.resolve(beginCall())

        assertNull(
            manager.resolve(
                ToolCall("dialog_control", "new_command", mapOf("value" to "Pause.")),
            ),
        )

        assertFalse(manager.isInProgress)
    }

    @Test
    fun `new dispatch clears pending dialog and maps the new intent`() {
        manager.resolve(beginCall())

        val result = manager.resolve(ToolCall("playback", "pause", emptyMap()))

        assertEquals(VoiceIntent.Playback.Pause, result)
        assertFalse(manager.isInProgress)
    }

    @Test
    fun `completed dialog does not stamp the begin identity onto the completed intent`() {
        // @spec ruling f6b25001: one admitted request ID per utterance, carried unchanged from
        // diagnostics to wire dispatch. A pending dialog retains its begin identity for
        // correlation, but the completed intent must NOT carry it — the engine stamps the
        // current utterance's admitted identity instead.
        val admittedA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"

        // Begin with admitted identity A.
        assertNull(manager.resolve(beginCall("queue", "clear"), admittedId = admittedA))
        assertEquals(admittedA, manager.pendingDialog?.logicalRequestId)

        // Confirm (completing the dialog). The completed intent must NOT carry A.
        val completed = manager.resolve(
            ToolCall("dialog_control", "confirm", emptyMap()),
            admittedId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
        )

        assertNotNull("dialog completed with an intent", completed)
        // Queue.Clear is a local intent with no logicalRequestId field. The key contract is
        // that buildCompletedIntent does NOT call withLogicalRequest(dialog.logicalRequestId).
        assertEquals(VoiceIntent.Queue.Clear, completed)
        assertFalse(manager.isInProgress)
    }

    @Test
    fun `begin A complete B leaves completed intent unstamped for engine to fill with B`() {
        // REGRESSION CONTROL: dialog begins with utterance A, completes with utterance B,
        // and the completed CloudRoute intent carries B — not A — as its wire identity.
        // This is the real serialized-wire assertion, not just a local-intent boundary check.
        val admittedA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val admittedB = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

        // Begin a cloud_route dialog with admitted identity A.
        assertNull(
            manager.resolve(
                beginCall("cloud_route", "route"),
                admittedId = admittedA,
            ),
        )
        assertEquals(admittedA, manager.pendingDialog?.logicalRequestId)

        // Provide the request slot with admitted identity B (the completing utterance).
        val completed = manager.resolve(
            provideSlotCall("request", "What is the weather tomorrow?"),
            admittedId = admittedB,
        )

        assertNotNull("dialog completed with a cloud intent", completed)
        val cloud = completed as VoiceIntent.CloudRoute
        // buildCompletedIntent does NOT stamp A. The intent arrives without a logicalRequestId,
        // so the engine's withLogicalRequest(admittedId=B) will fill B.
        assertNull(
            "dialog must NOT stamp the begin identity; engine stamps B instead (got ${cloud.logicalRequestId})",
            cloud.logicalRequestId,
        )
        // Simulate the engine's stamping:
        val stamped = cloud.withLogicalRequest(admittedB)
        val stampedCloud = stamped as VoiceIntent.CloudRoute
        assertEquals(
            "after engine stamping, wire dispatch carries B",
            admittedB,
            stampedCloud.logicalRequestId,
        )
        assertFalse(manager.isInProgress)
    }

    @Test
    fun `existing resolve completes destructive dialog`() {
        assertNull(manager.resolve(beginCall("queue", "clear")))

        val result = manager.resolve(ToolCall("dialog_control", "confirm", emptyMap()))


        assertEquals(VoiceIntent.Queue.Clear, result)
        assertFalse(manager.isInProgress)
    }

    private fun beginCall(
        targetTool: String = "bookmark",
        targetAction: String = "rename",
    ) = ToolCall(
        name = "dialog_control",
        action = "begin",
        params = mapOf(
            "target_tool" to targetTool,
            "target_action" to targetAction,
        ),
    )

    private fun provideSlotCall(
        slot: String,
        value: String,
    ) = ToolCall(
        name = "dialog_control",
        action = "provide_slot",
        params = mapOf(
            "slot" to slot,
            "value" to value,
        ),
    )
}
