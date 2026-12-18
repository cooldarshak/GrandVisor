package app.grandvisor

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BenchmarkSummaryTest {
    private fun pilot(value: String): String {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry("player-pilot-summary.json"))
            it.write(value.toByteArray())
            it.closeEntry()
        }
        return BenchmarkSummary.pilot(bytes.toByteArray().inputStream())
    }

    @Test fun boundedPilotIsReadOnlyAndRequiresMatchingScopeAndCounts() {
        val row = JSONObject().put("result","COMPLETE_SCREEN_ONLY")
        assertThrows(IllegalArgumentException::class.java) { pilot(row.toString()) }
        row.put("scope","SYNTHETIC_AVC_AND_HEVC_VIDEO_ONLY_TEXTURE_UPDATE")
        assertTrue(pilot(row.toString()).contains("Inconsistent"))
        row.put("arms",JSONArray(List(12){ JSONObject() }))
            .put("pairs",JSONArray(List(6){ JSONObject().put("status","MATCHED_SCREEN_ONLY") }))
        assertTrue(pilot(row.toString()).contains("matched pairs 6/6"))
        assertThrows(IllegalArgumentException::class.java) { pilot(" ".repeat(2*1024*1024)+row.toString()) }
    }

    @Test fun interruptedAndStaleReceiptsStayUnverified() {
        val report = JSONObject().put("run",1).put("result","IN_PROGRESS")
            .put("terminalArchiveReceipt",JSONObject().put("run",2).put("result","COMPLETE").put("zipPublished",true))
        assertTrue(BenchmarkSummary.campaign(report).contains("publication unconfirmed"))
        assertTrue(BenchmarkSummary.player(report.put("reason","WORKER_NATIVE_CRASH")).contains("Crashed"))
        assertTrue(BenchmarkSummary.player(report.put("reason","USER_STOP")).contains("Cancelled"))
    }

    @Test fun playerRequiresEveryScoredPairAndBothEnginesButSeparatesStartup() {
        val report=JSONObject().put("result","COMPLETE_SCREEN_ONLY").put("surfaceReleased",true)
        for (prefix in listOf("","seek","rapidSeek","http","httpRecovery","httpStartup","httpMoving")) {
            val pairs=JSONArray()
            val arms=JSONArray()
            repeat(if (prefix.isEmpty()) 5 else 2) { index ->
                val engines=if (index%2==0) listOf("MEDIA3","RUST_NDK") else listOf("RUST_NDK","MEDIA3")
                engines.forEach { arms.put(JSONObject().put("arm",it)) }
                pairs.put(JSONObject().put("firstEngine",engines.first()).put("status",
                    if (prefix.isEmpty() && index==0) "INITIAL_PAIR" else "MATCHED_SCREEN_ONLY"))
            }
            report.put(if (prefix.isEmpty()) "pairs" else prefix+"Pairs",pairs)
            report.put(if (prefix.isEmpty()) "arms" else prefix+"Arms",arms)
        }
        val complete=BenchmarkSummary.player(report)
        assertTrue(complete.contains("Screen complete"))
        assertTrue(complete.contains("17/17 · matched 16/16"))
        assertTrue(complete.contains("Rapid seek · 2/2 matched"))
        report.put("surfaceReleased",false)
        assertTrue(BenchmarkSummary.player(report).contains("Inconsistent"))
        report.put("surfaceReleased",true)
        report.getJSONArray("rapidSeekArms").getJSONObject(0).put("arm","RUST_NDK")
        assertTrue(BenchmarkSummary.player(report).contains("Inconsistent"))
        report.getJSONArray("rapidSeekPairs").remove(1)
        assertTrue(BenchmarkSummary.player(report).contains("Rapid seek · 1/2 matched"))
    }

    private fun action() = JSONObject().put("action","A22_CONTINUITY_2_TO_1").put("result","READY")
        .put("motionEvidence",JSONObject().put("peakActiveVideoDecoders",1).put("ownerChanges",0)
            .put("eglWindowEvidence",JSONObject().put("result","ADVANCING_SUBMISSIONS")
            .put("sourceRevision",2).put("expectedRevision",2)
            .put("windows",JSONArray().put(JSONObject().put("tile",7).put("firstSwapUs",20)
                .put("retained",true).put("retainedPtsAdvanced",true).put("previousTile",1)
                .put("preCommandSwapUs",-10).put("previousSwapUs",-10).put("previousPtsUs",80)
                .put("previousSource",0).put("retainedSwitchGapUs",30)
                .put("source",0).put("expectedSource",0).put("firstPtsUs",100).put("secondPtsUs",130)
                .put("secondSwapUs",50).put("submittedFrames",2).put("maxAdvancingGapUs",30)))))
        .put("programmeAudioContinuity",JSONObject().put("result","NO_AUDIO_DISRUPTION_EVENT_OBSERVED"))
        .put("uiVisibilityDurationMs",JSONObject(PlanA22UiVisibility.waitRoles.associateWith { 0 }))

    @Test fun readinessAloneDoesNotProveAContinuityRound() {
        val arm = JSONObject().put("index",2).put("actionStart",0)
        fun verdict(row: JSONObject, counts: List<Int> = listOf(1), replacement: Boolean = false) =
            PlanA31Continuity.review(arm,JSONArray().put(row),counts,replacement).getString("result")
        assertEquals("OBSERVED_INTERNAL_ONLY",verdict(action()))
        for (key in listOf("retained","previousTile","preCommandSwapUs","previousSwapUs","previousPtsUs",
            "retainedPtsAdvanced","retainedSwitchGapUs","previousSource")) {
            val bad=action()
            bad.getJSONObject("motionEvidence").getJSONObject("eglWindowEvidence")
                .getJSONArray("windows").getJSONObject(0).remove(key)
            assertEquals(key,"PARTIAL_CONTINUITY_EVIDENCE",verdict(bad))
        }
        for (row in listOf(action().put("uiVisibilityDurationMs",JSONObject()),
            action().also { it.getJSONObject("uiVisibilityDurationMs").put("LOCAL_VIDEO_WAIT_BADGE",-1) },
            action().put("result","FAILED"), action().put("motionEvidence",JSONObject.NULL),
            action().put("uiVisibilityDurationMs",JSONObject().put("BUFFERING_RING",1)),
            action().put("programmeAudioContinuity",JSONObject().put("result","UNVERIFIED")),
            action().also { it.getJSONObject("motionEvidence").put("peakActiveVideoDecoders",2) },
            action().also { it.getJSONObject("motionEvidence").getJSONObject("eglWindowEvidence").put("expectedRevision",3) },
            action().also { it.getJSONObject("motionEvidence").getJSONObject("eglWindowEvidence")
                .getJSONArray("windows").getJSONObject(0).put("expectedSource",1) },
            action().also { it.getJSONObject("motionEvidence").getJSONObject("eglWindowEvidence")
                .getJSONArray("windows").getJSONObject(0).put("maxAdvancingGapUs",101000) })) {
            assertEquals("PARTIAL_CONTINUITY_EVIDENCE",verdict(row))
        }
        assertEquals("PARTIAL_CONTINUITY_EVIDENCE",verdict(action(),listOf(1,2)))
        assertEquals("PARTIAL_CONTINUITY_EVIDENCE",verdict(action(),replacement=true))
    }
}
