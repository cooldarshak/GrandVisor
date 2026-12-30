package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class A12ReportTest {
    private val start = 9_010_000_000_000_000L
    private fun attempt() = JSONObject().put("intent",1).put("intentNs",start).put("prepNs",0)
        .put("initiated",true).put("experiment","E3").put("index",0)
    private fun receipt(ns: Long) = JSONObject().put("id",1).put("intent",1).put("clock","MONOTONIC")
        .put("tapMonotonicNs",start+1).put("firstMovingNs",start+2).put("confirmedMovingNs",start+ns)
        .put("firstMovingCodecPtsUs",0).put("confirmedMovingCodecPtsUs",1)
        .put("frameEvidenceScope","EGL_COMPOSITOR_TIMESTAMP").put("outcome","MOVING_REQUESTED_ATLAS")
        .put("switchTiming",JSONObject().put("intent",1))
        .put("a7",JSONObject().put("intent",1).put("category","FRESH_NETWORK").put("senderOnly",false)
            .put("continuityObserved",true))

    @Test fun usesExactDeadlineAndKeepsFailures() {
        val a = attempt()
        A12Report.observe(a,receipt(699_999_999L))
        assertEquals("OBSERVED",a.getString("state"))
        assertEquals(699_999_999L,a.getLong("elapsedNs"))
        val b = attempt()
        A12Report.observe(b,receipt(700_000_000L))
        assertEquals("FAIL",b.getString("state"))
        A12Report.observe(b,receipt(100_000_000L))
        assertEquals(700_000_000L,b.getLong("elapsedNs"))
        val run = JSONObject().put("surface","TV").put("route","TV").put("live",false).put("secure",false)
            .put("attempts",JSONArray().put(b).put(a))
        val grid = A12Report.matrix(run)
        assertEquals(24,grid.length())
        assertEquals("Fail",grid.getJSONObject("TV TV clear replay").getString("E3"))
        assertEquals("Open",grid.getJSONObject("TV TV protected replay").getString("E3"))
        assertTrue(A12Report.summary(run).contains("First failure"))
    }

    @Test fun requiresMatchingClocksIntentAndAdvancingPair() {
        for (key in listOf("intent","clock","frameEvidenceScope","confirmedMovingNs","confirmedMovingCodecPtsUs")) {
            val a = attempt()
            A12Report.observe(a,receipt(100_000_000).apply { remove(key) })
            assertEquals("OPEN",a.getString("state"))
            assertTrue(!a.has("elapsedNs"))
        }
    }

    @Test fun textureSubmissionIsOnlyALowerBoundAndNeverPassesDisplay() {
        for (duration in listOf(699_999_999L,700_000_000L,3_505_818_000L)) {
            val a=attempt()
            A12Report.observe(a,receipt(duration).put("frameEvidenceScope","TEXTURE_VIEW_SWAP_SUBMISSION"))
            assertEquals(duration,a.getLong("submissionNs"))
            assertTrue(!a.has("elapsedNs"))
            assertEquals("SUBMISSION_ONLY",a.getString("evidence"))
            assertEquals(if(duration<700_000_000L) "OPEN" else "FAIL",a.getString("state"))
        }
    }

    @Test fun preparationAndEarlierMissesStayInsideDeadline() {
        val a = attempt().put("prepNs",500_000_000)
        A12Report.observe(a,receipt(200_000_000))
        assertEquals("FAIL",a.getString("state"))
        val b = attempt().put("missed",true)
        A12Report.observe(b,receipt(100_000_000))
        assertEquals("FAIL",b.getString("state"))
    }

    @Test fun journalIsBoundedAndRejectsFreeText() {
        val id = 998877L
        A12Trace.event(id,"https://example.invalid/")
        repeat(130) { A12Trace.event(id,"queue",it.toLong()) }
        val trace = requireNotNull(A12Trace.snapshot(id))
        assertEquals(128,trace.getJSONArray("events").length())
        assertEquals(3,trace.getInt("dropped"))
        assertTrue(!trace.toString().contains("example"))
    }

    @Test fun upperBoundIncludesTransportWithoutClaimingReceiverPresentation() {
        val row = attempt()
        val pair = JSONObject().put("senderReceiptNs",start+2_000_000_000L)
            .put("receiverMotionNs",200_000_000L)
        val report = receipt(50_000_000).put("receiver",pair)
        A12Report.observe(row,report)
        assertEquals("OPEN",row.getString("state"))
        assertEquals(2_000_000_000L,row.getLong("upperBoundNs"))
        assertTrue(!row.has("elapsedNs"))
        pair.put("receiverMotionNs",700_000_000L)
        val late = attempt()
        A12Report.observe(late,report)
        assertEquals("FAIL",late.getString("state"))
    }

    @Test fun independentSessionsAndPartsStaySeparateFromRepeatedCallbacks() {
        fun part(session:String, ordinal:Int, id:Int, variant:String="BASELINE") = JSONObject()
            .put("id",session).put("session",session).put("build",193).put("part",ordinal)
            .put("candidate",variant).put("qualification",true)
            .put("attempts",JSONArray().put(attempt().put("intent",id).put("state","OBSERVED")))
        val coverage = A12Coverage(part("A",0,1))
        coverage.include(part("A",0,1))
        coverage.include(part("A",1,2))
        coverage.include(part("A",2,2))
        coverage.include(part("B",0,1))
        coverage.include(part("C",0,1))
        coverage.include(part("D",0,1,"CANDIDATE"))
        coverage.include(part("E",0,1).put("build",194))
        val groups = coverage.detail()
        assertEquals(2,groups.length())
        assertEquals(3,groups.getJSONObject(0).getInt("sessions"))
        assertEquals(4,groups.getJSONObject(0).getInt("initiated"))
        assertEquals(96,groups.getJSONObject(0).getInt("remainingAttempts"))
        assertEquals(1,coverage.duplicateCallbacks)
    }

    @Test fun lateReceiptCannotEraseAnEarlierContinuityFault() {
        val row = attempt().put("state","FAIL").put("continuity","Fail").put("reason","CONTINUITY_BREAK")
        A12Report.observe(row,receipt(700_000_000L))
        assertEquals("Fail",row.getString("continuity"))
        assertEquals("Fail",row.getString("timing"))
        assertEquals("DEADLINE",row.getString("reason"))
    }

    @Test fun exportOnceForEntireQualificationIncludingInterruptedFinalRound() {
        assertEquals("Download/Pitwall/",BenchmarkPublication.A12_FOLDER)
        val folder=java.nio.file.Files.createTempDirectory("a12-publication").toFile()
        try {
            val journal=A12Journal(folder)
            val auto=A12Report.AutoPublication()
            repeat(100) { round ->
                journal.archive()
                val checkpoint=JSONObject().put("id",java.util.UUID.randomUUID().toString())
                    .put("round",round).put("attempts",JSONArray())
                    .put("state",if (round==99) "RUNNING" else "FINISHED")
                journal.save(checkpoint)
                auto.committed(checkpoint)
            }
            assertTrue(auto.finish(journal) { latest, history ->
                assertEquals("INTERRUPTED",latest.getString("state"))
                assertEquals(99,latest.getInt("round"))
                assertEquals(100,history.count())
            })
            assertTrue(!auto.finish(journal) { _,_ -> error("duplicate") })
            assertTrue(!A12Report.AutoPublication().finish(journal) { _,_ -> error("stale export") })
        } finally { folder.deleteRecursively() }
    }

    @Test fun failedPublicationKeepsManualRetryAndRejectsUnownedHead() {
        val folder=java.nio.file.Files.createTempDirectory("a12-publication").toFile()
        try {
            val journal=A12Journal(folder)
            val checkpoint=JSONObject().put("id",java.util.UUID.randomUUID().toString())
                .put("attempts",JSONArray()).put("state","FINISHED")
            journal.save(checkpoint)
            val auto=A12Report.AutoPublication()
            auto.committed(checkpoint)
            val failure=runCatching { auto.finish(journal) { _,_ -> throw java.io.IOException() } }
            assertTrue(failure.exceptionOrNull() is java.io.IOException)
            assertEquals(checkpoint.getString("id"),journal.load()?.getString("id"))
            auto.committed(JSONObject().put("id","different"))
            val stale=runCatching { auto.finish(journal) { _,_ -> throw AssertionError() } }
            assertTrue(stale.exceptionOrNull() is IllegalStateException)
        } finally { folder.deleteRecursively() }
    }
}
