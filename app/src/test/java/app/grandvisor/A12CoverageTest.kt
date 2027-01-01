package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class A12CoverageTest {
    @Test fun sameBuildNumberCannotPoolDifferentSourceCommits() {
        val run = JSONObject().put("build",215).put("sourceSha","a".repeat(40))
            .put("surface","MOBILE").put("route","PHONE").put("remote",false)
            .put("id","original").put("attempts",JSONArray().put(attempt(1)))
        val data = A12Coverage(run)
        assertTrue(data.include(run))
        val changed = JSONObject(run.toString()).put("id","changed").put("sourceSha","b".repeat(40))
        assertTrue(!data.include(changed))
        assertTrue(!data.include(JSONObject(changed.toString()).apply { remove("sourceSha") }))
        assertEquals(1,data.detail().getJSONObject(0).getInt("initiated"))
    }

    @Test fun receiverAndRelaySameIntentHaveSeparateContinuityAndRestoration() {
        fun checkpoint(mode: String, restored: Boolean, state: String) = JSONObject()
            .put("build",215).put("sourceSha","a".repeat(40))
            .put("surface","MOBILE").put("route","GRANDVISOR").put("remote",mode=="RECEIVER")
            .put("device","device").put("session","session").put("id","campaign").put("part",0)
            .put("ownerMode",mode).put("restored",restored)
            .put("attempts",JSONArray().put(attempt(1).put("state",state)))
        val receiver = checkpoint("RECEIVER",true,"OPEN")
        val data = A12Coverage(receiver)
        assertTrue(data.include(receiver))
        assertTrue(data.include(checkpoint("RELAY",false,"FAIL")))
        assertEquals(0,data.duplicateCallbacks)
        val detail = data.detail()
        assertEquals(2,detail.length())
        assertTrue(!detail.getJSONObject(0).getBoolean("unrestored"))
        assertEquals(0,detail.getJSONObject(0).getInt("failed"))
        assertTrue(detail.getJSONObject(1).getBoolean("unrestored"))
        assertEquals(1,detail.getJSONObject(1).getInt("failed"))
        assertEquals(0,detail.getJSONObject(1).getInt("confirmed"))
        assertEquals(0,detail.getJSONObject(1).getInt("programmeObserved"))
        assertTrue(!detail.getJSONObject(1).getBoolean("receiverOwned"))
        assertTrue(!data.include(JSONObject(receiver.toString()).put("remote",false)))
        assertTrue(!data.include(JSONObject(receiver.toString()).put("ownerMode","LOCAL")))
        assertTrue(!data.include(JSONObject(receiver.toString()).put("route","TV")))
    }

    @Test fun bakedSenderAndReceiverDoNotShareTheSameIntentOrRestoration() {
        val sender = JSONObject().put("surface","TV").put("route","GOOGLE").put("ownerMode","BAKED")
            .put("remote",false).put("id","run").put("session","session").put("restored",true)
            .put("attempts",JSONArray().put(attempt(1)))
        val receiver = JSONObject(sender.toString()).put("remote",true).put("restored",false)
        val data = A12Coverage(sender)
        assertTrue(data.include(sender))
        assertTrue(data.include(receiver))
        assertEquals(0,data.duplicateCallbacks)
        val detail = data.detail()
        assertEquals(2,detail.length())
        assertTrue(!detail.getJSONObject(0).getBoolean("unrestored"))
        assertTrue(detail.getJSONObject(1).getBoolean("unrestored"))
    }

    private fun attempt(id:Int, submitted:Boolean = false): JSONObject {
        val feeds = JSONArray()
        for (source in listOf("main","onboard")) {
            feeds.put(JSONObject().put("source",source).put("firstNs",120L).put("secondNs",150L)
                .put("codecEpoch",6).put("atlasGeneration",2))
        }
        val scope = if (submitted) "TEXTURE_VIEW_SWAP_SUBMISSION" else "EGL_COMPOSITOR_TIMESTAMP"
        val report = JSONObject().put("intent",id).put("frameEvidenceScope",scope)
            .put("confirmedMovingNs",150L).put("firstMovingCodecEpoch",6).put("firstMovingAtlasGeneration",2)
            .put("feeds",feeds).put("a7",JSONObject().put("intent",id).put("senderOnly",false)
                .put("continuityObserved",true))
        return JSONObject().put("intent",id).put("intentNs",100L).put("report",report)
            .put("experiment","E4").put("feedCount",2).put("initiated",true)
            .put(if (submitted) "submissionNs" else "elapsedNs",50L)
            .put("state",if (submitted) "OPEN" else "OBSERVED")
    }

    private fun coverage(route:String, vararg rows:JSONObject): A12Coverage {
        val run = JSONObject().put("session","s").put("surface",if (route=="TV") "TV" else "MOBILE")
            .put("route",route).put("secure",true).put("live",true).put("attempts",JSONArray(rows.toList()))
        return A12Coverage(run).apply { include(run) }
    }

    @Test fun checkpointOrderAndOtherRoutesCannotRestoreAnotherOwner() {
        fun run(route:String,part:Int,restored:Boolean) = JSONObject().put("session","s").put("id","same")
            .put("surface","MOBILE").put("route",route).put("part",part).put("restored",restored)
            .put("attempts",JSONArray().put(attempt(part+1)))
        val data=A12Coverage(JSONObject())
        assertTrue(data.include(run("PHONE",1,true)))
        assertTrue(data.include(run("PHONE",0,false)))
        assertTrue(data.include(run("GOOGLE",1,false)))
        assertEquals(2,data.detail().length())
        assertEquals(0,data.duplicateCallbacks)
        assertEquals(1,(0..1).count { data.detail().getJSONObject(it).getBoolean("unrestored") })
        assertTrue(!data.include(run("PHONE",1,false)))
        assertTrue(!data.include(run("PHONE",1,true)))
        assertTrue((0..1).all { data.detail().getJSONObject(it).getBoolean("unrestored") })
    }

    @Test fun naturalAndInjectedReceiptsNeverShareEvidence() {
        fun row(i:Int) = attempt(i).put("operation","DIRECTOR_NATURAL").put("controller","DIRECTOR")
        val natural = row(2).put("injected",false).put("driver","44").put("naturalSignal",
            JSONObject().put("intent",2).put("detectedNs",100L).put("drivers","44"))
        assertTrue(!A12Campaign.hasNaturalSignal(natural))
        natural.getJSONObject("report").put("tapMonotonicNs",110L)
            .put("naturalSignal", JSONObject(natural.getJSONObject("naturalSignal").toString()))
        val data=coverage("PHONE",row(1).put("injected",true),natural,row(3).put("injected",false))
        assertTrue(A12Campaign.hasNaturalSignal(natural))
        val stale = JSONObject(natural.toString())
        stale.getJSONObject("report").getJSONObject("naturalSignal").put("drivers", "16")
        assertTrue(!A12Campaign.hasNaturalSignal(stale))
        assertTrue(!A12Campaign.hasNaturalSignal(JSONObject(natural.toString()).put("intent",9)))
        val detail=data.detail()
        assertEquals(setOf("NATURAL","INJECTED","UNVERIFIED"),
            (0 until detail.length()).map { detail.getJSONObject(it).getString("signal") }.toSet())
    }

    @Test fun programmeObservationsDoNotTurnTextureSubmissionsIntoDisplayProof() {
        val submitted = attempt(1,true)
        val fault = attempt(2,true).put("continuity","Fail").put("state","FAIL")
        val setup = attempt(3).put("initiated",false).put("continuity","Fail").put("state","FAIL")
        val missing = attempt(4).apply { getJSONObject("report").getJSONObject("a7").put("intent",5) }
        val coverage = coverage("PHONE",submitted,submitted,fault,setup,missing)
        val counts = coverage.detail().getJSONObject(0)
        assertEquals(3,counts.getInt("initiated"))
        assertEquals(1,counts.getInt("programmeObserved"))
        assertEquals(1,counts.getInt("continuityFailed"))
        assertEquals(1,counts.getInt("setupContinuityFailed"))
        assertEquals(1,counts.getInt("continuityUnknown"))
        assertEquals(2,counts.getInt("textureSubmissions"))
        assertEquals(0,counts.getInt("confirmed"))
        assertTrue(coverage.progress().contains("2 TextureView submissions"))
    }

    @Test fun allRequestedFeedsMustAdvanceWithinTheSameGeneration() {
        val partial = attempt(1).apply { getJSONObject("report").getJSONArray("feeds").remove(1) }
        val stale = attempt(2).apply {
            getJSONObject("report").getJSONArray("feeds").getJSONObject(0).put("codecEpoch",5)
        }
        val repeated = attempt(3).apply {
            getJSONObject("report").getJSONArray("feeds").getJSONObject(1).put("source","main")
        }
        val late = attempt(4).apply {
            getJSONObject("report").getJSONArray("feeds").getJSONObject(0).put("secondNs",151L)
        }
        val counts = coverage("TV",partial,stale,repeated,late,attempt(5)).detail().getJSONObject(0)
        assertEquals(5,counts.getInt("programmeObserved"))
        assertEquals(4,counts.getInt("incompleteFeedReceipts"))
        assertEquals(4,counts.getInt("gaps"))
        assertEquals(1,counts.getInt("confirmed"))
    }

    @Test fun duplicateCallbacksNeverMultiplyGapsOrHideAnEarlierFault() {
        val ok = attempt(1)
        val late = attempt(1).put("timing","Fail")
        val incomplete = attempt(2,true)
        val data = coverage("TV",ok,late,late,ok,incomplete,incomplete)
        val counts = data.detail().getJSONObject(0)
        assertEquals(2,counts.getInt("initiated"))
        assertEquals(1,counts.getInt("failed"))
        assertEquals(2,counts.getInt("gaps"))
        assertEquals(4,data.duplicateCallbacks)
        assertTrue(data.progress().contains("1 failed · 2 gaps"))
        assertEquals("Fail",data.matrix().getJSONObject("TV TV protected live").getString("E4"))
    }

    @Test fun conflictingReceiptRevokesTimingProgrammeResourcesAndPhaseOnlyOnce() {
        fun row(id: Int, moving: Long, phase: Int) = attempt(id).apply {
            put("experiment","E6").put("phase",phase).put("actualPhase",phase)
                .put("phaseIndexed",true).put("phaseReady",true).put("positionMs",1L+phase)
                .put("entryUs",1000L).put("entryEndUs",25000L).put("entryFrames",24)
                .put("offsetUs",phase*1000L).put("elapsedNs",moving-100L)
                .put("continuity","Observed").put("attemptCpuMs",2L).put("attemptWallNs",100L).put("pssKb",30L)
            val report = getJSONObject("report").put("confirmedMovingNs",moving)
                .put("uiWindow",JSONObject().put("p95Ms",10).put("frames",12)
                    .put("overDeadline",0).put("stalls100Ms",0).put("lostReports",0))
            val feeds = report.getJSONArray("feeds")
            for (i in 0 until feeds.length()) feeds.getJSONObject(i).put("secondNs",moving)
        }
        val fast = row(2,150L,4)
        val slower = row(1,170L,2)
        val conflict = row(1,190L,3).put("continuity","Fail")
        for (attempts in listOf(listOf(slower,fast,conflict,conflict),listOf(conflict,fast,slower,slower))) {
            val run = JSONObject().put("surface","TV").put("route","TV").put("session","s").put("frames",24)
                .put("attempts",JSONArray(attempts))
            val data = A12Coverage(run).apply { include(run) }
            val counts = data.detail().getJSONObject(0)
            assertEquals(2,counts.getInt("initiated"))
            assertEquals(1,counts.getInt("failed"))
            assertEquals(1,counts.getInt("gaps"))
            assertEquals(1,counts.getInt("confirmed"))
            assertEquals(1,counts.getInt("programmeObserved"))
            assertEquals(1,counts.getInt("continuityFailed"))
            assertEquals(50L,counts.getLong("worstNs"))
            assertEquals("[4]",counts.getJSONArray("realisedPhases").toString())
            assertEquals(1,counts.getJSONObject("resources").getInt("samples"))
            assertEquals(1,counts.getJSONObject("resources").getInt("unmeasured"))
            assertTrue(data.progress().contains("Conflicting attempts · 1"))
            val summary = A12Report.summary(run)
            assertTrue(summary.contains("Initiated 2 · confirmed 1 · missing 1"))
            assertTrue(summary.contains("Timing · Pass 0 · Fail 0 · Open 2"))
            assertTrue(slower.has("elapsedNs"))
        }
    }

    @Test fun objectFieldOrderCannotInvalidateTheSameReceipt() {
        val original = attempt(1)
        fun reorder(value: Any): Any = when (value) {
            is JSONObject -> JSONObject().apply {
                value.keys().asSequence().sortedDescending().forEach { put(it,reorder(value.get(it))) }
            }
            is JSONArray -> JSONArray((0 until value.length()).map { reorder(value.get(it)) })
            else -> value
        }
        val data = coverage("PHONE",original,reorder(original) as JSONObject)
        assertEquals(1,data.duplicateCallbacks)
        assertEquals(1,data.detail().getJSONObject(0).getInt("confirmed"))
        assertTrue(data.progress().contains("Conflicting attempts · 0"))
    }

    @Test fun missingOrInconsistentReceiptsCannotCountAsObserved() {
        val wrongDuration = attempt(1).put("elapsedNs",49L)
        val wrongSource = attempt(2).apply {
            getJSONObject("report").getJSONArray("feeds").getJSONObject(0).put("source",JSONObject.NULL)
        }
        val missing = attempt(3).apply { remove("report") }
        val truncated = attempt(4).apply { getJSONObject("report").put("dropped",1) }
        val counts = coverage("PHONE",wrongDuration,wrongSource,missing,truncated).detail().getJSONObject(0)
        assertEquals(4,counts.getInt("gaps"))
        assertEquals(1,counts.getInt("confirmed")) // Valid clock retained even if the trace dropped events.
        assertEquals(1,counts.getInt("incompleteFeedReceipts"))
    }

    @Test fun phaseCoverageRequiresAnIndexedReadyEntry() {
        fun phase(id:Int) = attempt(id).put("experiment","E6").put("phase",id).put("actualPhase",id)
            .put("phaseIndexed",true).put("phaseReady",true).put("positionMs",1L+id)
            .put("entryUs",1000L).put("entryEndUs",25000L).put("entryFrames",24).put("offsetUs",id*1000L)
        val rows = JSONArray().put(phase(1)).put(phase(2).put("phaseReady",false))
            .put(phase(3).put("phaseIndexed",false)).put(phase(4).apply { remove("entryUs") })
        val run = JSONObject().put("route","TV").put("frames",24).put("attempts",rows)
        val counts = A12Coverage(run).apply { include(run) }.detail().getJSONObject(0)
        assertEquals("[1]",counts.getJSONArray("realisedPhases").toString())
        assertEquals(3,counts.getInt("gaps"))
    }

    @Test fun neitherCastRouteInheritsSenderContinuityOrDisplayProof() {
        for (route in listOf("GRANDVISOR","GOOGLE")) {
            val receiver = attempt(1).put("upperBoundNs",200L)
            receiver.getJSONObject("report").put("receiver",JSONObject().put("intent",1).put("layoutRevision",2).put("senderDispatchNs",110L).put("senderReceiptNs",300L))
            val badClock = attempt(3).put("upperBoundNs",199L)
            badClock.getJSONObject("report").put("receiver",JSONObject().put("intent",3).put("layoutRevision",3).put("senderDispatchNs",110L).put("senderReceiptNs",300L))
            val counts = coverage(route,receiver,attempt(2),badClock).detail().getJSONObject(0)
            assertEquals(1,counts.getInt("receiverBounds"))
            assertEquals(3,counts.getInt("gaps"))
            assertEquals(3,counts.getInt("continuityUnknown"))
            assertEquals(0,counts.getInt("confirmed"))
            assertEquals(0,counts.getInt("programmeObserved"))
        }
    }

    @Test fun continuityFailureIsBindingInEitherOrderEvenAfterDeadlineMiss() {
        val good = attempt(1)
        val miss = attempt(1).put("timing","Fail")
        val broken = attempt(1).put("continuity","Fail")
        for (rows in listOf(listOf(good,miss,broken,broken),listOf(broken,broken,miss,good))) {
            val counts = coverage("TV",*rows.toTypedArray()).detail().getJSONObject(0)
            assertEquals(1,counts.getInt("initiated"))
            assertEquals(1,counts.getInt("continuityFailed"))
            assertEquals(0,counts.getInt("programmeObserved"))
            assertEquals(0,counts.getInt("continuityUnknown"))
            assertEquals(1,counts.getInt("failed"))
            assertEquals(1,counts.getInt("gaps"))
        }
    }
}
