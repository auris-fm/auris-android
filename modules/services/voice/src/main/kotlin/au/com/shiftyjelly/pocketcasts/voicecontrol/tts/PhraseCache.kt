package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

/**
 * In-memory phrase cache for the local voice (spec tts.md §Load, release and
 * cache): generated audio keyed by the resolved voice (model + speaker) and
 * text — NOT the language subtag, so aliases of one voice share entries — bounded
 * to [capacityBytes], least recently used out first. Releasing a model evicts
 * its entries.
 */
class PhraseCache(private val capacityBytes: Int = DEFAULT_CAPACITY_BYTES) {

    data class Entry(val samples: FloatArray, val sampleRate: Int) {
        val sizeBytes: Int = samples.size * FLOAT_BYTES
    }

    private data class Key(val model: String, val text: String, val speaker: Int)

    // One monitor for the whole cache: a released engine's worker can still
    // be reading or writing entries while the owner thread evicts the model,
    // so every access — including the test-visible counters — is serialized
    // and an eviction can never observe a concurrent structural change.
    private val lock = Any()

    private val map = LinkedHashMap<Key, Entry>()
    private var totalBytes = 0

    /** Number of cached entries. Test visibility. */
    val size: Int get() = synchronized(lock) { map.size }

    val totalCachedBytes: Int get() = synchronized(lock) { totalBytes }

    fun get(model: String, text: String, speaker: Int): Entry? = synchronized(lock) {
        val key = Key(model, text, speaker)
        val entry = map.remove(key) ?: return null
        // LRU: re-insert at the most-recently-used end.
        map[key] = entry
        entry
    }

    /** Caches [entry]; evicts least-recently-used entries while over capacity. */
    fun put(model: String, text: String, speaker: Int, entry: Entry) = synchronized(lock) {
        require(entry.sizeBytes <= capacityBytes) {
            "phrase audio (${entry.sizeBytes} B) exceeds the whole cache capacity ($capacityBytes B)"
        }
        val key = Key(model, text, speaker)
        remove(key)
        map[key] = entry
        totalBytes += entry.sizeBytes
        evictWhileOverCapacity()
    }

    /** Drops every entry of one model (spec: deleting/resident-release scoping). */
    fun evictModel(model: String) {
        synchronized(lock) {
            val iterator = map.entries.iterator()
            while (iterator.hasNext()) {
                val e = iterator.next()
                if (e.key.model == model) {
                    totalBytes -= e.value.sizeBytes
                    iterator.remove()
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
            totalBytes = 0
        }
    }

    private fun evictWhileOverCapacity() {
        val iterator = map.entries.iterator()
        while (totalBytes > capacityBytes && iterator.hasNext()) {
            val oldest = iterator.next()
            totalBytes -= oldest.value.sizeBytes
            iterator.remove()
        }
    }

    private fun remove(key: Key) {
        map.remove(key)?.let { totalBytes -= it.sizeBytes }
    }

    companion object {
        const val DEFAULT_CAPACITY_BYTES = 4 * 1024 * 1024
        const val FLOAT_BYTES = 4
    }
}
