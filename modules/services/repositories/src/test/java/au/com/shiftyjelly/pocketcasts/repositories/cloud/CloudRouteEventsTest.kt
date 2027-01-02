package au.com.shiftyjelly.pocketcasts.repositories.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for [CloudRouteEvents] — specifically the [CloudRouteEvents.decode]
 * method and its internal [CloudRouteEvents.peel] JSON stripping logic.
 */
class CloudRouteEventsTest {

    @Test
    fun `decode parses action event with params`() {
        val text = """{"type":"action","tool":"playback","action":"seek_relative","params":{"delta_seconds":30,"direction":"forward"}}"""
        val event = CloudRouteEvents.decode(text)
        assert(event is CloudRouteEvent.Action)
        val action = event as CloudRouteEvent.Action
        assertEquals("playback", action.tool)
        assertEquals("seek_relative", action.action)
        assertEquals("30", action.params["delta_seconds"]?.toString())
        assertEquals("forward", action.params["direction"])
    }

    @Test
    fun `decode parses result event`() {
        // Flat, not nested: frames.ts ResultFrame is `{type:"result"} & payload`, and
        // session.ts merges with `{ type: event, ...payload }`. CloudSearchResults is the payload.
        val text = """{"type":"result","kind":"episode_results","scope":"library","items":[]}"""
        val event = CloudRouteEvents.decode(text)
        assert(event is CloudRouteEvent.Result)
    }

    @Test
    fun `decode parses done event with nullable tokens`() {
        val text = """{"type":"done","outcome":"completed","usage":{"input_tokens":42,"output_tokens":150,"speech":{"amount":0,"unit":"characters"}}}"""
        val event = CloudRouteEvents.decode(text)
        assert(event is CloudRouteEvent.Done)
        val done = event as CloudRouteEvent.Done
        assertEquals(42, done.inputTokens)
        assertEquals(150, done.outputTokens)
    }

    @Test
    fun `decode parses done event with null tokens`() {
        val text = """{"type":"done","outcome":"interrupted","usage":{"input_tokens":null,"output_tokens":null,"speech":{"amount":null,"unit":"unavailable"}}}"""
        val event = CloudRouteEvents.decode(text)
        assert(event is CloudRouteEvent.Done)
        val done = event as CloudRouteEvent.Done
        assertEquals(null, done.inputTokens)
        assertEquals(null, done.outputTokens)
        assertEquals(CloudRouteEvent.Outcome.Interrupted, done.outcome)
    }

    @Test
    fun `decode parses connected event and carries its negotiated codec`() {
        // The handshake is where the codec arrives - the protocol has no `auth` frame.
        val text = """{"type":"connected","codec":"opus@48k","reservation_id":"r-1"}"""
        val event = CloudRouteEvents.decode(text)
        assertEquals(CloudRouteEvent.Connected(codec = "opus@48k"), event)
    }

    @Test
    fun `decode rejects a connected frame without a codec`() {
        val event = CloudRouteEvents.decode("""{"type":"connected"}""")
        assertEquals(null, event)
    }

    @Test
    fun `decode parses error event`() {
        val text = """{"type":"error","code":"invalid_response","message":"bad payload"}"""
        val event = CloudRouteEvents.decode(text)
        assert(event is CloudRouteEvent.Error)
        val err = event as CloudRouteEvent.Error
        assertEquals("invalid_response", err.code)
        assertEquals("bad payload", err.message)
    }

    @Test
    fun `decode returns null for unknown type`() {
        val text = """{"type":"unknown","data":true}"""
        val event = CloudRouteEvents.decode(text)
        assertEquals(null, event)
    }

    @Test
    fun `decode returns null for invalid JSON`() {
        val event = CloudRouteEvents.decode("{invalid json}")
        assertEquals(null, event)
    }

    @Test
    fun `decode returns null for empty string`() {
        val event = CloudRouteEvents.decode("")
        assertEquals(null, event)
    }

    @Test
    fun `typeOf maps known discriminators verbatim`() {
        assertEquals("action", CloudRouteEvents.typeOf("""{"type":"action","tool":"playback"}"""))
        assertEquals("done", CloudRouteEvents.typeOf("""{"type":"done","outcome":"completed"}"""))
    }

    @Test
    fun `typeOf collapses an unknown discriminator to the fixed marker`() {
        // A failed decode may still name the frame's kind, but the persisted log
        // must never carry arbitrary frame text: a hostile or unknown type value
        // collapses to the marker, byte for byte.
        val hostile = """{"type":"seek\u0000to\u00e9villain"}"""
        assertEquals("unrecognized", CloudRouteEvents.typeOf(hostile))
        assertEquals("unrecognized", CloudRouteEvents.typeOf("""{"tool":"playback"}"""))
    }

    @Test
    fun `decode parses pending_resolution with its pending id and outcome`() {
        // cloud-assistant.md, Turn control fields: the server answers the turn's
        // pending_confirmation with one pending_resolution naming the record and its outcome.
        val confirm = CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"p-1","outcome":"confirm"}""")
        assertEquals(CloudRouteEvent.PendingResolution("p-1", CloudRouteEvent.PendingResolutionOutcome.Confirm), confirm)
        assertEquals(
            CloudRouteEvent.PendingResolutionOutcome.Deny,
            (CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"p-2","outcome":"deny"}""") as CloudRouteEvent.PendingResolution).outcome,
        )
        assertEquals(
            CloudRouteEvent.PendingResolutionOutcome.Cancel,
            (CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"p-3","outcome":"cancel"}""") as CloudRouteEvent.PendingResolution).outcome,
        )
        assertEquals(
            CloudRouteEvent.PendingResolutionOutcome.NewCommand,
            (CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"p-4","outcome":"new_command"}""") as CloudRouteEvent.PendingResolution).outcome,
        )
    }

    @Test
    fun `a pending_resolution with a blank id or unknown outcome decodes to null, not a guess`() {
        // An unknown outcome is not silently mapped: executing on a guess could send what the
        // listener refused. Null means the sink sees no resolution and the pending flow cancels.
        assertNull(CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"","outcome":"confirm"}"""))
        assertNull(CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"p-1","outcome":"maybe"}"""))
        assertNull(CloudRouteEvents.decode("""{"type":"pending_resolution","pending_id":"p-1"}"""))
    }

    @Test
    fun `pending_resolution is a parseable frame type`() {
        assertEquals("pending_resolution", CloudRouteEvents.typeOf("""{"type":"pending_resolution","pending_id":"p-1","outcome":"confirm"}"""))
    }
}
