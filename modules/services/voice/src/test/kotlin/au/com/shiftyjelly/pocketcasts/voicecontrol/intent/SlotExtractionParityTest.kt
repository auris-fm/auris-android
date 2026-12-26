package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import java.security.MessageDigest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The shared slot-extraction fixture (training/function-call slot_extraction.json) as a
 * REQUIRED CI check: every case must produce exactly the same call on device as in
 * training — the phones execute what the fixture freezes, or the build fails. The file is
 * pinned byte-for-byte by `slot_extraction_fixture_sha256` in the release manifest; the
 * second test proves the pinned sha matches the bundled fixture, so a stale pin or an
 * edited fixture fails loudly. Vendored from core PR 409 at `73b07847` (slot_extraction.json,
 * 159 cases) until it merges to main.
 */
@RunWith(RobolectricTestRunner::class)
class SlotExtractionParityTest {

    private val fixture: String by lazy {
        javaClass.getResourceAsStream("/slot_extraction.json")!!
            .readBytes().decodeToString()
    }

    @Test
    fun everyFixtureCaseExtractsExactlyTheFrozenCall() {
        val cases = JSONArray(fixture)
        assertTrue("the shared fixture must not be empty", cases.length() > 0)
        val failures = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val tool = case.getString("tool")
            val action = case.getString("action")
            val utterance = case.getString("utterance")
            val isSlotFailure = case.isNull("params")
            val extracted = SlotExtractor.extract(tool, action, utterance)
            if (isSlotFailure) {
                if (extracted != null) {
                    failures += "[$utterance] expected slot failure, got ${extracted.params}"
                }
            } else {
                val expectedObj = case.getJSONObject("params")
                if (extracted == null) {
                    failures += "[$utterance] expected $expectedObj, got slot failure"
                } else {
                    val expectedParams = expectedObj.let { obj ->
                        val map = mutableMapOf<String, Any>()
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            map[key] = obj.get(key)
                        }
                        map
                    }
                    assertEquals(
                        "[$utterance] key set",
                        expectedParams.keys,
                        extracted.params.keys,
                    )
                    for ((key, expectedValue) in expectedParams) {
                        val actualValue = extracted.params[key]
                        val expectedNumber = (expectedValue as? Number)?.toDouble()
                        val actualNumber = (actualValue as? Number)?.toDouble()
                        if (expectedNumber != null && actualNumber != null) {
                            assertEquals("[$utterance] $key", expectedNumber, actualNumber, 0.0)
                        } else {
                            assertEquals("[$utterance] $key", expectedValue, actualValue)
                        }
                    }
                }
            }
        }
        assertTrue(
            "slot extraction must match the shared fixture exactly:\n" +
                failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }

    @Test
    fun theBundledFixtureMatchesThePinnedManifestSha() {
        val bundled = sha256(fixture)
        // The pinned value in the release manifest (latest.json). Update BOTH together:
        // this constant and `slot_extraction_fixture_sha256` in the release pipeline.
        assertEquals(FIXTURE_SHA256, bundled)
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val FIXTURE_SHA256 = "a8f9f042baae5b28ed21eba6b654aeb7c7ed402888127a10407f80436d780bc6"
    }
}
