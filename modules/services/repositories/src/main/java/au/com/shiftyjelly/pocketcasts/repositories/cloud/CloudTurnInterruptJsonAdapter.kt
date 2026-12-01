package au.com.shiftyjelly.pocketcasts.repositories.cloud

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter

/**
 * Serialises the mid-turn `interrupt` frame (interruption contract, path 1: the socket is still
 * open). The playback position is omitted when unknown rather than sent as zero — a zero would
 * claim the user spoke at the very start of the answer.
 */
internal class CloudTurnInterruptJsonAdapter : JsonAdapter<CloudTurnFrame.Interrupt>() {
    override fun toJson(writer: JsonWriter, value: CloudTurnFrame.Interrupt?) {
        if (value == null) {
            writer.nullValue()
            return
        }
        writer.beginObject()
        writer.name("type").value("interrupt")
        writer.name("request_id").value(value.requestId)
        value.playbackPositionMs?.let { writer.name("playback_position_ms").value(it) }
        writer.endObject()
    }

    override fun fromJson(reader: JsonReader): CloudTurnFrame.Interrupt {
        // The client only ever writes this frame; reading it exists so Moshi is satisfied.
        reader.skipValue()
        throw UnsupportedOperationException("the client does not read interrupt frames")
    }
}
