package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CameraTrialTest {
    private val phone = CameraOutput(CameraOutput.Route.PHONE,false,false,false)
    private fun report(category: String, ms: Double, lane: Int = 1, op: String = "PICKER") =
        JSONObject().put("id",1).put("outcome","MOVING_REQUESTED_ATLAS")
            .put("a6",JSONObject().put("controller",op).put("detectionToTraceMs",23))
            .put("a7",JSONObject().put("category",category).put("missingAtApply","VIDEO")
                .put("confirmedMs",ms).put("continuityObserved",true))
            .put("switchTiming",JSONObject()
                .put("atIntent",JSONObject().put("visibleCount",1))
                .put("pickerActivation",JSONObject().put("choiceToApplyMs",10))
                .put("reads",JSONArray().put(JSONObject().put("source","CACHE").put("role","VIDEO")
                    .put("lane",lane).put("completed",true).put("bytes",2048))))

    private fun CameraTrial.picks() = JSONObject(checkpoint().substringAfter("A7_EXPERIMENT ")).getJSONArray("picks")

    @Test fun preparedNeedsIncomingBytesAndCarriesBothClocksAcrossRotation() {
        val a = CameraTrial(CameraTrial.Mode.PREPARED,phone,1L)
        a.record(report("PREPARED",525.0),"44",850,true,true)
        val frozen = a.freeze()
        a.record(report("PREPARED",525.0,0),"1",440,true,true)
        a.record(report("FRESH_NETWORK",123.0),"22",440,true,true)
        assertEquals(1,frozen.picks().length())
        val first = frozen.picks().getJSONObject(0)
        assertEquals(535,first.getInt("motionMs"))
        assertEquals(1385,first.getInt("withPreparationMs"))
        assertTrue(a.summary().contains("1/3 verified"))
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
        b.record(report("FRESH_NETWORK",689.0),"2",125,true,false)
        b.record(report("FRESH_NETWORK",690.0),"3",125,true,false)
        b.record(report("FRESH_NETWORK",990.0),"4",125,true,false)
        b.record(report("FRESH_NETWORK",9.0),"5",100,false,true)
        b.record(report("PREPARED",90.0),"6",100,true,true)
        val cold = report("FRESH_NETWORK",329.0)
        cold.getJSONObject("a7").put("missingAtApply","MASTER")
        b.record(cold,"7",120,true,true)
        assertTrue(b.summary(), b.summary().contains("3/7 verified · 1 under 700 ms · 2 under 1 s"))
        assertTrue(b.summary().contains("p95 1000 ms"))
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
        e.put("coldCamera",A7PhoneEvidence.coldCamera(r))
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
