package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun attachColdNetworkChain(row: JSONObject) {
    row.put("addedSources", JSONArray().put("driver"))
    row.getJSONObject("a7").put("missingAtApply", "MASTER")
    val timing = row.optJSONObject("switchTiming") ?: JSONObject().also { row.put("switchTiming", it) }
    timing.put("atIntent", JSONObject().put("incomingCount",1).put("visibleCount",1)
        .put("incomingAlreadyInstalled",0).put("pendingPreviouslySelected",0))
    if (row.getJSONObject("a6").optString("controller") == "DIRECTOR") {
        row.put("input", JSONObject().put("source","DIRECTOR_PIT_OPEN"))
    } else timing.getJSONObject("pickerActivation").put("freshOnboardAtChoice", true).put("predecodeAtApply","NONE")
    timing.put("verifiedReadinessAtActivation", JSONObject().put("incomingSupply", JSONArray().put("MASTER")))
    val reads = JSONArray()
    for ((i, role) in listOf("MASTER","VIDEO_PLAYLIST","INIT","VIDEO").withIndex())
        reads.put(JSONObject().put("role",role).put("lane",1).put("requestId",i+1)
            .put("completed",true).put("bytes",50).put("beginMs",i*10).put("endMs",i*10+9))
    timing.put("reads",reads)
}

class CameraTrialTest {
    private val phone = CameraOutput(CameraOutput.Route.PHONE,false,false,false)
    private fun report(category: String, ms: Double, lane: Int = 1, op: String = "PICKER") =
        JSONObject().put("id",1).put("outcome","MOVING_REQUESTED_ATLAS")
            .put("a6",JSONObject().put("controller",op).put("detectionToTraceMs",23))
            .put("a7",JSONObject().put("category",category).put("missingAtApply","VIDEO")
                .put("confirmedMs",ms).put("continuityObserved",true).put("bodyHistory","UNSEEN_IN_EPOCH"))
            .put("switchTiming",JSONObject()
                .put("atIntent",JSONObject().put("visibleCount",1).put("incomingCount",1))
                .put("pickerActivation",JSONObject().put("choiceToApplyMs",10).put("applyToTraceMs",3))
                .put("reads",JSONArray().put(JSONObject().put("source","CACHE").put("role","VIDEO")
                    .put("lane",lane).put("completed",true).put("bytes",2048))
                    .put(cached("MASTER")).put(cached("VIDEO_PLAYLIST")).put(cached("INIT"))))

    private fun cached(role: String, stored: Int = -15) = JSONObject().put("role",role)
        .put("lane",1).put("source","CACHE").put("completed",true).put("storedFromTraceMs",stored)

    private fun metadataOnly(ms: Double) = report("FRESH_NETWORK",ms).apply {
        val video = getJSONObject("switchTiming").getJSONArray("reads").getJSONObject(0)
        video.remove("source")
        video.put("requestId",5).put("beginMs",20).put("endMs",31)
    }

    private fun CameraTrial.picks() = JSONObject(checkpoint().substringAfter("A7_EXPERIMENT ")).getJSONArray("picks")

    @Test fun preparedNeedsIncomingBytesAndCarriesBothClocksAcrossRotation() {
        val a = CameraTrial(CameraTrial.Mode.PREPARED,phone,1L)
        a.record(report("PREPARED",525.0),"44",850,true,true)
        val frozen = a.freeze()
        a.record(report("PREPARED",525.0,0),"1",440,true,true)
        a.record(report("FRESH_NETWORK",123.0),"22",440,true,true)
        val mixed = report("PREPARED",418.0)
        mixed.getJSONObject("switchTiming").getJSONArray("reads")
            .put(JSONObject().put("role","VIDEO").put("lane",1).put("source","JOINED")
                .put("completed",true).put("bytes",2048))
        a.record(mixed,"55",430,true,false)
        assertEquals("PREPARED_BODY_UNVERIFIED", a.picks().getJSONObject(3).getString("qualification"))
        assertEquals(1,frozen.picks().length())
        val first = frozen.picks().getJSONObject(0)
        assertEquals(535,first.getInt("motionMs"))
        assertEquals(1385,first.getInt("withPreparationMs"))
        assertTrue(a.summary().contains("1/4 verified"))
        assertTrue(a.summary().contains("p95 with prep 1385 ms"))
        val h = DiagnosticHistory()
        h.retain(frozen.checkpoint())
        h.retain(a.checkpoint())
        assertEquals(listOf(a.checkpoint()), h.context())
        val b = CameraTrial(CameraTrial.Mode.METADATA,phone,2L)
        h.retain(b.checkpoint())
        assertEquals(listOf(a.checkpoint(),b.checkpoint()),h.context())
        h.clear()
        assertTrue(h.context().isEmpty())
    }

    @Test fun freshExperimentCountsMissesAndStrictThresholds() {
        val b = CameraTrial(CameraTrial.Mode.METADATA,phone,2L)
        b.failed("1","PREPARATION_DECLINED",51)
        b.record(metadataOnly(689.0),"2",125,true,false)
        b.record(metadataOnly(690.0),"3",125,true,false)
        b.record(metadataOnly(990.0),"4",125,true,false)
        b.record(metadataOnly(9.0),"5",100,false,true)
        b.record(report("PREPARED",90.0),"6",100,true,true)
        val cold = metadataOnly(329.0)
        cold.getJSONObject("a7").put("missingAtApply","MASTER")
        cold.getJSONObject("switchTiming").getJSONArray("reads").getJSONObject(1).remove("source")
        b.record(cold,"7",120,true,true)
        assertTrue(b.summary(), b.summary().contains("3/7 verified · 1 under 700 ms · 2 under 1 s"))
        assertTrue(b.summary().contains("p95 1000 ms"))
    }

    @Test fun actualMetadataReadsMustAllPrecedeChoiceEvenWhenSnapshotDisagrees() {
        val trial = CameraTrial(CameraTrial.Mode.METADATA,phone,1)
        val ready = metadataOnly(580.0)
        ready.getJSONObject("a7").put("missingAtApply","PLAYLIST")
        trial.record(ready,"44",800,true,false)
        val first = trial.picks().getJSONObject(0)
        assertEquals("PLAYLIST",first.getString("missing"))
        assertEquals("CACHE_BEFORE_CHOICE",first.getString("prerequisites"))
        assertTrue(first.getBoolean("verified"))
        assertEquals(590,first.getInt("motionMs"))
        assertEquals(1390,first.getInt("withPreparationMs"))

        val late = metadataOnly(580.0)
        val reads = late.getJSONObject("switchTiming").getJSONArray("reads")
        reads.getJSONObject(2).put("storedFromTraceMs",-3) // after choice but before the trace
        trial.record(late,"43",800,true,false)
        assertEquals("CACHE_AFTER_CHOICE",trial.picks().getJSONObject(1).getString("prerequisites"))
        assertFalse(trial.picks().getJSONObject(1).getBoolean("verified"))
        reads.getJSONObject(2).put("source","JOINED")
        trial.record(late,"18",800,true,false)
        assertEquals("JOINED",trial.picks().getJSONObject(2).getString("prerequisites"))
        assertFalse(trial.picks().getJSONObject(2).getBoolean("verified"))
        reads.getJSONObject(2).put("source","CACHE").remove("storedFromTraceMs")
        trial.record(late,"63",800,true,false)
        assertEquals("CACHE_TIME_UNKNOWN",trial.picks().getJSONObject(3).getString("prerequisites"))
        assertFalse(trial.picks().getJSONObject(3).getBoolean("verified"))
    }

    @Test fun missingAndTruncatedReportsCannotDisappearFromCoverage() {
        val trial = CameraTrial(CameraTrial.Mode.OBSERVE, phone, 1)
        val row = metadataOnly(400.0)
        val evidence = row.remove("a7")
        trial.record(row, "44", 0, true, null)
        assertTrue(trial.hasAttempts("PICKER"))
        assertFalse(trial.complete("PICKER"))
        trial.record(row.put("a7", evidence), "44", 0, true, null)
        assertEquals(1, trial.count)
        assertTrue(trial.complete("PICKER"))
        row.getJSONObject("switchTiming").put("dropped", 1)
        trial.record(row.put("id", 2), "55", 0, true, null)
        assertFalse(trial.complete("PICKER"))
        assertEquals("TRACE_INCOMPLETE", trial.picks().getJSONObject(1).getString("qualification"))
    }

    @Test fun pendingDirectorSelectionCanBeReplacedByItsTerminalReceipt() {
        val trial = CameraTrial(CameraTrial.Mode.OBSERVE,phone,1)
        trial.failed("44","INTERRUPTED",0L,1L,"DIRECTOR")
        assertTrue(trial.hasAttempts("DIRECTOR"))
        assertTrue(trial.freeze().picks().getJSONObject(0).isNull("motionMs"))
        val report = report("UNVERIFIED",600.0,op="DIRECTOR").put("outcome","DIRECTOR_CANCELLED")
        report.getJSONObject("a7").remove("confirmedMs")
        trial.record(report,"44",0L,false,null)
        assertEquals(1,trial.count)
        assertEquals("DIRECTOR_CANCELLED",trial.picks().getJSONObject(0).getString("outcome"))
        assertFalse(trial.picks().getJSONObject(0).getBoolean("verified"))
    }

    @Test fun ordinaryObservationRequiresProgrammeEvidenceAndDoesNotScoreSenders() {
        for (route in CameraOutput.Route.entries) {
            val c = CameraTrial(CameraTrial.Mode.OBSERVE,phone.copy(route=route),3L)
            repeat(31) { c.record(report("UNVERIFIED",699.0,op="DIRECTOR"),"",0L,true,null) }
            assertTrue(c.full)
            assertEquals(30,c.picks().length())
            assertEquals(route == CameraOutput.Route.PHONE || route == CameraOutput.Route.TV,
                c.picks().getJSONObject(0).getBoolean("verified"))
            assertEquals(722,c.picks().getJSONObject(0).getInt("motionMs"))
        }
    }

    @Test fun coldObservationSeparatesControllerClocksAndDoesNotPromoteMetadataHits() {
        val capture = CameraTrial(CameraTrial.Mode.OBSERVE,phone,42L)
        fun record(controller: String, cold: Boolean, healthy: Boolean) {
            val row = report("FRESH_NETWORK",680.0,op=controller)
            if (cold) attachColdNetworkChain(row)
            row.getJSONObject("a7").put("coldCamera",cold)
            capture.record(row,"5",0L,healthy,null)
        }
        record("PICKER",true,true)      // 690 ms including the choice
        record("DIRECTOR",true,true)    // 703 ms including detection
        record("DIRECTOR",true,false)
        record("DIRECTOR",false,true)
        assertTrue(capture.summary().contains("Manual cold · 1/1 verified · 1 under 700 ms"))
        assertTrue(capture.summary().contains("Director cold · 1/2 verified · 0 under 700 ms · 1 under 1 s"))
    }

    @Test fun joinedOrCachedBodyCannotBorrowAnOtherwiseColdChain() {
        for (source in listOf("JOINED","CACHE")) {
            val row = report("FRESH_NETWORK", 400.0)
            attachColdNetworkChain(row)
            row.getJSONObject("a7").put("coldCamera", true)
            row.getJSONObject("switchTiming").getJSONArray("reads").put(JSONObject()
                .put("role","VIDEO").put("source",source).put("lane",1).put("earlyRequestId",4)
                .put("bytes",50).put("completed",true).put("endMs",40))
            assertEquals("FRESH_NETWORK", A7PhoneEvidence.category(row))
            assertFalse(A7PhoneEvidence.coldCamera(row))
            val trial = CameraTrial(CameraTrial.Mode.COLD,phone,42L)
            trial.record(row,"44",0,true,null)
            assertFalse(trial.picks().getJSONObject(0).getBoolean("coldCamera"))
            assertEquals(0 to 0, trial.coldCounts("PICKER"))
        }
    }

    @Test fun coldCameraRequiresEveryRequestOnThisLaneAndIncludesChoiceTime() {
        val r=report("FRESH_NETWORK",690.0).put("addedSources",JSONArray().put("driver"))
        val timing=r.getJSONObject("switchTiming")
        timing.getJSONObject("atIntent").put("incomingCount",1)
            .put("incomingAlreadyInstalled",0).put("pendingPreviouslySelected",0)
        timing.getJSONObject("pickerActivation").put("freshOnboardAtChoice",true).put("predecodeAtApply","NONE")
        timing.put("verifiedReadinessAtActivation",JSONObject().put("incomingSupply",JSONArray().put("MASTER")))
        val reads=JSONArray()
        timing.put("reads",reads)
        for ((index,role) in listOf("MASTER","VIDEO_PLAYLIST","VIDEO","INIT").withIndex()) {
            assertFalse(A7PhoneEvidence.coldCamera(r))
            reads.put(JSONObject().put("role",role).put("lane",1).put("requestId",index+1)
                .put("completed",true).put("bytes",50).put("beginMs",2).put("endMs",30))
        }
        assertTrue(A7PhoneEvidence.coldCamera(r))
        val failed = JSONObject().put("role","MASTER").put("lane",1).put("requestId",247)
            .put("completed",false).put("bytes",JSONObject.NULL).put("discardedBodyBytes",0)
            .put("beginMs",0).put("endMs",1)
        val retried = JSONArray().put(failed)
        for (i in 0 until reads.length()) retried.put(reads.get(i))
        timing.put("reads",retried)
        assertTrue(A7PhoneEvidence.coldCamera(r))
        failed.put("discardedBodyBytes",1)
        assertFalse(A7PhoneEvidence.coldCamera(r))
        failed.put("discardedBodyBytes",0).put("endMs",5)
        assertFalse(A7PhoneEvidence.coldCamera(r))
        timing.put("reads",reads)
        val init=reads.getJSONObject(3)
        init.put("lane",0)
        assertFalse(A7PhoneEvidence.coldCamera(r))
        init.put("lane",1).put("source","JOINED")
        assertFalse(A7PhoneEvidence.coldCamera(r))
        init.remove("source")
        init.put("beginMs",-2)
        assertFalse(A7PhoneEvidence.coldCamera(r))
        init.put("beginMs",2)
        val d=CameraTrial(CameraTrial.Mode.COLD,phone,42L)
        val e=r.getJSONObject("a7")
        d.record(r,"1",0,true,false)
        e.put("missingAtApply","MASTER").put("coldCamera",A7PhoneEvidence.coldCamera(r))
        d.record(r,"2",0,true,false)
        d.record(r,"3",10,true,false)
        d.record(r,"4",0,false,false)
        assertTrue(d.summary(), d.summary().contains("1/4 verified · 0 under 700 ms · 1 under 1 s"))
        assertTrue(d.picks().getJSONObject(1).getBoolean("coldCamera"))
    }

    @Test fun directorMustMatchTheActiveEventAndUseItsOwnNetworkReceipt() {
        val events = DirectorEventCoverage()
        val key = DirectorEventCoverage.Key(DirectorView.OVERTAKES,1400,listOf("2","8"))
        events.sample(1,phone,1500,setOf(key),emptySet()) {}
        val now = System.nanoTime()
        assertNotNull(events.waitMillis(1,phone,"OVERTAKES",setOf("8"),now))
        assertNull(events.waitMillis(2,phone,"OVERTAKES",setOf("8"),now))
        assertNull(events.waitMillis(1,phone,"OVERTAKES",setOf("8","9"),now))
        val input = JSONObject().put("source","DIRECTOR_VIEW_OVERTAKES")
        val r = report("UNVERIFIED",400.0,op="DIRECTOR").put("input",input)
            .put("addedSources",JSONArray().put("eight"))
        val timing = r.getJSONObject("switchTiming")
        timing.remove("pickerActivation")
        timing.put("atIntent",JSONObject().put("incomingCount",1).put("visibleCount",1)
            .put("incomingAlreadyInstalled",0).put("pendingPreviouslySelected",0))
        timing.put("verifiedReadinessAtActivation",JSONObject().put("incomingSupply",JSONArray().put("VIDEO")))
        assertEquals("UNVERIFIED",A7PhoneEvidence.category(r))
        timing.getJSONArray("reads").getJSONObject(0).put("source","NETWORK").put("requestId",4).put("beginMs",6)
        assertEquals("FRESH_NETWORK",A7PhoneEvidence.category(r))
        events.sample(1,phone,1650,emptySet(),emptySet()) {}
        assertNull(events.waitMillis(1,phone,"OVERTAKES",setOf("8"),System.nanoTime()))
    }

    @Test fun cameraPeriodFailureExpiresAtTheBoundaryOrOnOwnerChange() {
        val retry = CameraTimelineRetry()
        val scope = CameraTimelineRetry.Scope(10,4,5,"programme",540,1080)
        val session = Any()
        fun failPeriod() = retry.reject("43",scope,session,2_000_000,2_424_960,1)
        failPeriod()
        assertFalse(retry.blocked("23",scope,session,2_003_000,2000))
        assertTrue(retry.blocked("43",scope,session,2_003_000,2000))
        assertFalse(retry.blocked("43",scope,session,2_424_960,2000))
        failPeriod()
        assertFalse(retry.blocked("43",scope.copy(clockEpoch=6),session,0,2000))
        failPeriod()
        assertFalse(retry.blocked("43",scope,Any(),0,2000))
        failPeriod()
        assertFalse(retry.blocked("43",scope.copy(network=6),session,0,2000))
        failPeriod()
        assertFalse(retry.blocked("43",scope,session,0,120001))
    }
}
