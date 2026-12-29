package app.grandvisor.cast.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PairedReplayPreparationKeyTest {
    @Test fun finalLayoutAndAdvancingClockDoNotInvalidateTheSamePreparedOffer() {
        for (live in listOf(false, true)) for (protected in listOf(false, true)) {
            val body = offer(live, protected)
            val prepared = PairedReplayPreparationKey.parse(body)
            assertNotNull(prepared)
            body.put("time", 55.1).put("volume", 0)
            metadata(body).put("pitwallScene", JSONObject().put("sources", 3))
            assertEquals(prepared, PairedReplayPreparationKey.parse(body))
        }
    }

    @Test fun wrongRelayLoadProgrammeOrGrantCannotClaimPreparedBytes() {
        val prepared = PairedReplayPreparationKey.parse(offer(live = true, protected = true))
        val mismatches: List<(JSONObject) -> Unit> = listOf(
            { it.put("url", "https://192.168.0.4/p/different/manifest.mpd") },
            { metadata(it).put("playbackId", "other-candidate") },
            { metadata(it).put("pitwallLiveContinuation", "other-active-load") },
            { metadata(it).getJSONObject("pitwallStream").put("wallClockBaseMs", 1_800_000_001_000L) },
            { metadata(it).getJSONObject("pitwallStream").put("originUs", 2_500_123L) },
            { metadata(it).put("pitwallAudio", 1) },
            { metadata(it).put("pitwallProgrammeInitId", "z".repeat(43)) },
            { metadata(it).put("pitwallAutomaticCamera", true) },
            { metadata(it).put("pitwallLicense", ReceiverLicenseRequest(7L, listOf(11, 23), 11).encode()) },
        )
        assertNotNull(prepared)
        for (change in mismatches) {
            val final = offer(live = true, protected = true)
            change(final)
            val key = PairedReplayPreparationKey.parse(final)
            assertNotNull(key)
            assertNotEquals(prepared, key)
        }
    }

    @Test fun malformedPlaybackAndMixedLiveReplayCannotBecomeSpeculativeWork() {
        val configure: List<(JSONObject) -> Unit> = listOf(
            { metadata(it).put("pitwallAudio", "0") },
            { metadata(it).put("playbackId", "incumbent") },
            { metadata(it).put("pitwallDirect", true) },
            { metadata(it).put("pitwallLiveContinuation", "incumbent") },
            { metadata(it).getJSONObject("pitwallStream").put("originUs", 2_501_123L) },
            { metadata(it).getJSONObject("pitwallStream").put("videoRepresentationId", "other") },
            { metadata(it).put("pitwallLicense", JSONObject().put("token", "forbidden")) },
        )
        for (change in configure) {
            val body = offer(live = false, protected = false)
            change(body)
            assertNull(PairedReplayPreparationKey.parse(body))
        }
    }

    @Test fun clearHlsKeepsTheExactPreviousLoadProgrammeAndRelay() {
        val previous = JSONObject().put("playbackId", "incumbent")
            .put("pitwallClearArchive", JSONObject().put("version", 1).put("contentId", 7L).put("programme", 11))
        val archive = previous.getJSONObject("pitwallClearArchive")
        val custom = JSONObject().put("playbackId", "candidate")
            .put("pitwallClearArchive", JSONObject(archive.toString()).put("previousId", "incumbent"))
        val body = JSONObject().put("container", "application/x-mpegURL")
            .put("url", "https://192.168.0.4/p/lease/master.m3u8")
            .put("metadata", JSONObject().put("custom", custom))
        val prepared = PairedPreparationKey.parse(body) as PairedArchivePreparationKey
        org.junit.Assert.assertTrue(PairedArchivePreparationKey.matchesIncumbent(previous, prepared))
        archive.put("programme", 12)
        org.junit.Assert.assertFalse(PairedArchivePreparationKey.matchesIncumbent(previous, prepared))
        custom.put("pitwallLicense", JSONObject())
        assertNull(PairedPreparationKey.parse(body))
        custom.remove("pitwallLicense")
        body.put("url", "https://192.168.0.4/p/changed/master.m3u8")
        assertNotEquals(prepared, PairedPreparationKey.parse(body))
    }

    private fun offer(live: Boolean, protected: Boolean): JSONObject {
        val metadata = JSONObject().put("playbackId", "candidate")
            .put(if (live) "pitwallLiveContinuation" else "pitwallReplayContinuation", "incumbent")
            .put("pitwallAudio", 0).put("pitwallProgrammeChannel", 11).put("pitwallProgrammeInitId", "a".repeat(43))
            .put("pitwallStream", JSONObject().put("live", live).put("contentId", 7L).put("originMs", 2_500L)
                .put("originUs", 2_500_111L).put("wallClockBaseMs", 1_800_000_000_000L)
                .put("videoRepresentationId", "cast-12345678-abcd-abcd-abcd-123456789abc-video"))
        if (protected) metadata.put("pitwallLicense", ReceiverLicenseRequest(7L, listOf(11, 12), 11).encode())
        return JSONObject().put("container", "application/dash+xml").put("url", "https://192.168.0.4:8887/p/lease/manifest.mpd")
            .put("time", 30.0).put("metadata", JSONObject().put("custom", metadata))
    }

    private fun metadata(body: JSONObject): JSONObject = body.getJSONObject("metadata").getJSONObject("custom")
}
