package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager.TimeMappingEntry
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The publication is the provenance contract's whole surface: bind, accumulate, publish, reset.
 * These cases drive the real write path -- the same setters, accumulator mutations and publishes
 * the manager's prepare/reset/cloud-only flows make -- so a change that lets a reader pair one
 * map's position with another map's provenance fails here.
 */
class FingerprintReferencePublicationTest {

    @Test
    fun `episode, digest and matched position are bound to one map snapshot across a replacement`() {
        // Reading matchedReferenceTime and the version separately lets a
        // reset/rebind or a same-episode reference replacement pair an OLD position with a NEW
        // digest. The digest is published together with the entries, so a read is always one whole
        // snapshot: the version never runs ahead of the entries it belongs to.
        val publication = FingerprintReferencePublication()
        publication.setActiveEpisode("ep")
        publication.setActiveReferenceVersion("v1")
        // A dense-enough map (gaps well under the highlight gap) around playback 15s:
        // playback p maps to reference 2p.
        for (p in 10..20) {
            // The real two-step every writer uses: mutate the accumulator, then publish.
            publication.mapping.insert(FingerprintTimingManager.TimeMappingEntry(playbackTime = p.toDouble(), referenceTime = (p * 2).toDouble()))
            publication.publish()
        }

        val first = publication.activeReference(15_000)!!
        assertEquals("ep", first.episodeUuid)
        assertEquals("v1", first.referenceVersion)
        assertEquals("old pair", Pair("v1", 30_000L), Pair(first.referenceVersion, first.matchedReferenceTimeMs))

        // THE REPLACEMENT: same episode, a DIFFERENT map (playback p maps to reference 3p) and new
        // reference bytes. Until the new map is published, a read still sees the WHOLE old snapshot;
        // after it, the whole new one. Neither pairs v2 with the old map's position, and the new
        // position differs from the old one, so a mixed pair could not pass silently.
        publication.setActiveReferenceVersion("v2")
        assertEquals(
            "before publication the read is still entirely the old snapshot",
            Pair("v1", 30_000L),
            publication.activeReference(15_000)!!.let { Pair(it.referenceVersion, it.matchedReferenceTimeMs) },
        )
        publication.mapping.replaceAll(
            (10..20).map { FingerprintTimingManager.TimeMappingEntry(playbackTime = it.toDouble(), referenceTime = (it * 3).toDouble()) },
        )
        publication.mapping.insert(FingerprintTimingManager.TimeMappingEntry(playbackTime = 21.0, referenceTime = 63.0))
        publication.publish()
        val second = publication.activeReference(15_000)!!
        assertEquals(
            "after publication the read is entirely the new snapshot",
            Pair("v2", 45_000L),
            Pair(second.referenceVersion, second.matchedReferenceTimeMs),
        )

        // RESET: the whole snapshot is retired, not just the digest. A rebind/stop resets the
        // accumulator, clears the provenance, and republishes -- the same order resetState uses.
        publication.mapping.reset()
        publication.setActiveEpisode(null)
        publication.setActiveReferenceVersion(null)
        publication.publish()
        assertEquals(null, publication.activeReference(15_000))
    }

    @Test
    fun `unknown provenance keeps the episode and mapped position in the real manager`() {
        // activeReference used to early-return when the digest was cleared,
        // discarding a valid mapped position. The cloud-only path clears the digest while
        // processCloudMatches still publishes usable entries -- the position must survive with a
        // null version; only the version is omitted downstream.
        val publication = FingerprintReferencePublication()
        publication.setActiveEpisode("ep")
        publication.setActiveReferenceVersion(null)
        for (p in 10..20) {
            // The real two-step every writer uses: mutate the accumulator, then publish.
            publication.mapping.insert(FingerprintTimingManager.TimeMappingEntry(playbackTime = p.toDouble(), referenceTime = (p * 2).toDouble()))
            publication.publish()
        }

        val active = publication.activeReference(15_000)!!
        assertEquals("ep", active.episodeUuid)
        assertEquals(null, active.referenceVersion)
        assertEquals(30_000L, active.matchedReferenceTimeMs)
    }

    @Test
    fun `a playback time outside matched content yields no position but the snapshot is still one object`() {
        val publication = FingerprintReferencePublication()
        publication.setActiveEpisode("ep")
        publication.setActiveReferenceVersion("v1")
        publication.mapping.insert(FingerprintTimingManager.TimeMappingEntry(playbackTime = 10.0, referenceTime = 20.0))
        publication.publish()

        // Far outside the map: no matched position, and the caller must not send provenance for it.
        val outside = publication.activeReference(999_000)!!
        assertEquals("v1", outside.referenceVersion)
        assertEquals(null, outside.matchedReferenceTimeMs)
    }
}
