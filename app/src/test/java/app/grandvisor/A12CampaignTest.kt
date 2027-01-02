package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class A12CampaignTest {
    @Test fun freshReplayStartsAtMinute29AndResumesKeepTheirClock() {
        assertEquals(1_740_000L, A12Campaign.replayStartMs(false, false, 7_200_000L))
        assertEquals(null, A12Campaign.replayStartMs(false, true, 7_200_000L))
        assertEquals(null, A12Campaign.replayStartMs(true, false, 0L))
        assertEquals(null, A12Campaign.replayStartMs(false, false, 900_000L))
    }

    @Test fun resetRemovesAllOwnedCamerasTogetherOrLeavesTheSceneAlone() {
        val main = Any()
        val extras = List(9) { Any() }
        val scene = extras + main
        assertEquals(extras, A12Campaign.resetTargets(scene,main) { it in extras })
        assertNull(A12Campaign.resetTargets(scene,main) { it !== extras.last() })
        assertNull(A12Campaign.resetTargets(extras,main) { true })
        assertTrue(A12Campaign.resetTargets(listOf(main),main) { false }!!.isEmpty())
    }

    @Test fun indexedReceiverGapsAreExplicitBeforeAnyExperimentPreparation() {
        val phase = A12Case("E6", "PHASE", "ADD", 2)
        val comparison = A12Case("E4", "MATCHED", "ADD", 2)
        assertNull(A12Campaign.indexedOwnerGap(phase, CameraOutput.Route.PHONE, false))
        assertNull(A12Campaign.indexedOwnerGap(comparison, CameraOutput.Route.TV, false))
        assertEquals("PAIRED_RECEIVER_PHASE_UNAVAILABLE",
            A12Campaign.indexedOwnerGap(phase, CameraOutput.Route.GRANDVISOR, true))
        assertEquals("GOOGLE_RECEIVER_PHASE_UNAVAILABLE",
            A12Campaign.indexedOwnerGap(comparison, CameraOutput.Route.GOOGLE, true))
        assertEquals("RECEIVER_OWNERSHIP_UNVERIFIED",
            A12Campaign.indexedOwnerGap(phase, CameraOutput.Route.GRANDVISOR, false))
        assertNull(A12Campaign.indexedOwnerGap(A12Case("E5", "NETWORK", "ADD", 2), CameraOutput.Route.GRANDVISOR, true))
        assertNull(A12Campaign.indexedOwnerGap(phase, CameraOutput.Route.GRANDVISOR, true, clearArchiveIndex = true))
        assertNotNull(A12Campaign.indexedOwnerGap(comparison, CameraOutput.Route.GRANDVISOR, true, clearArchiveIndex = true))
        assertNull(A12Campaign.indexedOwnerGap(comparison, CameraOutput.Route.GRANDVISOR, true, nativeReplayIndex = true))
        assertNull(A12Campaign.indexedOwnerGap(phase, CameraOutput.Route.GRANDVISOR, true, nativeLiveIndex = true))
        assertNotNull(A12Campaign.indexedOwnerGap(comparison, CameraOutput.Route.GRANDVISOR, true, nativeLiveIndex = true))
        val native = JSONObject().put("index", JSONObject().put("scope", "INDEXED_RECEIVER_SUBMISSION_INTERVAL")
            .put("controllerOriginMs", 1000).put("entryUs", 2000).put("entryEndUs", 1_002_000)
            .put("entryFrames", 25).put("phase", 2))
        assertEquals(listOf(1_002_000L,2_002_000L,25L,2L), A12Campaign.receiverReplayAnchor(native))
        native.getJSONObject("index").put("phase", 25)
        assertNull(A12Campaign.receiverReplayAnchor(native))
        val row = JSONObject()
        val index = JSONObject().put("scope", "INDEXED_RECEIVER_SUBMISSION_INTERVAL").put("entryFrames", 25).put("phase", 2)
        assertTrue(A12Campaign.recordReceiverPhase(row, JSONObject().put("index", index), 2, 25))
        assertEquals(2, row.getInt("actualPhase"))
        assertFalse(A12Campaign.recordReceiverPhase(row, null, 2, 25))
        assertFalse(row.has("actualPhase"))
    }

    @Test fun programmeClockPreservesTheObservedPositionAndRejectsStaleOrUnownedScopes() {
        val base = 1_745_000_000_000L
        val sample = requireNotNull(A12Campaign.liveClock("PAIRED_PROGRAMME_SAMPLE", base, 1000, 200))
        assertEquals(base+1000, sample.getLong("programmeUtcMs"))
        assertEquals(1000L, sample.getLong("samplePositionMs"))
        assertNull(A12Campaign.liveClock("PAIRED_PROGRAMME_SAMPLE", base, 1000, 251))
        assertNull(A12Campaign.liveClock("LOCAL_MEDIA_WINDOW", base, 1000, 1))
        assertNull(A12Campaign.liveClock("GOOGLE", base, 1000, 0))
    }

    @Test fun overlapAndSnapUseProbeStateOnlyDuringTheOwnedDrag() {
        for (saved in listOf(true,false)) {
            assertEquals(saved,A12Campaign.expectedSnap(saved,null))
            assertFalse(A12Campaign.expectedSnap(saved,"FREE_OVERLAP"))
            assertTrue(A12Campaign.expectedSnap(saved,"SNAP"))
            assertEquals(saved,A12Campaign.expectedSnap(saved,"REORDER"))
        }
    }

    @Test fun phaseRequiresCurrentInspectedIntervalAndSettledEdit() {
        val window=Triple(2_499_840_000L,2_501_760_000L,96)
        assertEquals(0,A12Campaign.phaseAt(window.first+10_000,window,96,true))
        assertEquals(95,A12Campaign.phaseAt(window.second-1,window,96,true))
        assertNull(A12Campaign.phaseAt(window.second,window,96,true))
        assertNull(A12Campaign.phaseAt(window.first,window,96,false))
        assertNull(A12Campaign.phaseAt(window.first,window,48,true))
        assertNull(A12Campaign.phaseAt(window.first,null,96,true))
        assertEquals(3,A12Campaign.phaseAt(60_000,Triple(0L,80_000L,4),4,true))
    }

    @Test fun coldStartupPrecedesWarmWorkAndBothLayoutArmsVisitEveryCount() {
        val plan=A12Campaign.plan(null,false,96,55L)
        assertEquals("STARTUP",plan.first().operation)
        assertEquals(A12Campaign.experiments,plan.map { it.experiment }.distinct())
        assertTrue(plan.all { it.feedCount in 1..10 && A12Case.from(it.json())==it })
        for(arm in listOf("RESIDENT","NETWORK")) {
            val sweep=plan.filter { it.experiment=="E5" && it.arm==arm }
            assertEquals((2..10).toList(),sweep.filter { it.operation=="ADD" }.map { it.feedCount })
            assertEquals((9 downTo 1).toList(),sweep.filter { it.operation=="REMOVE" }.map { it.feedCount })
            assertTrue(sweep.any { it.operation=="BATCH" && it.feedCount==8 })
            assertEquals(1,sweep.last().feedCount)
        }
    }

    @Test fun phasesUseRealCadenceAndNeverInventAnIndex() {
        assertEquals(emptyList<Int>(),A12Campaign.phases(0,true,1L))
        val quick=A12Campaign.phases(96,false,1L)
        assertEquals(8,quick.distinct().size)
        assertTrue(0 in quick && 95 in quick)
        val qualification=A12Campaign.phases(96,true,1L)
        assertEquals((0..95).toSet(),qualification.toSet())
        assertTrue(listOf(0,1,95).all { n -> qualification.count { it==n }==2 })
        assertEquals(qualification,A12Campaign.phases(96,true,1L))
        assertNotEquals(qualification,A12Campaign.phases(96,true,2L))
        assertEquals((0..23).toSet(),A12Campaign.phases(24,true,2L).toSet())
        assertEquals(-1,A12Campaign.plan("E6",true,0,2L).single().phase)
    }

    @Test fun recoveryKeepsDeadlineAndContinuityReceiptsEvenBeforeTerminalStateIsSaved() {
        val interrupted = JSONObject().put("index",0).put("state","RUNNING").put("continuity","Fail")
        val stale = JSONObject().put("index",1).put("state","OBSERVED").put("timing","Fail")
        val run = JSONObject().put("attempts",JSONArray().put(interrupted).put(stale))
            .put("state","RUNNING").put("plan",JSONArray().put(0).put(1))
        assertEquals(listOf(0,1),A12Campaign.pending(run,true))
        A12Campaign.recover(run)
        assertEquals("FAIL",interrupted.getString("state"))
        assertEquals("CONTINUITY_BREAK",interrupted.getString("reason"))
        assertEquals("FAIL",stale.getString("state"))
        assertEquals("DEADLINE",stale.getString("reason"))
        assertEquals(listOf(0,1),A12Campaign.pending(run,true))
    }

    @Test fun interruptionDoesNotEraseFirstDeadlineOrOvercountCompletedWork() {
        val id=UUID.randomUUID().toString()
        val dir=java.nio.file.Files.createTempDirectory("a12").toFile()
        try {
            val journal=A12Journal(dir)
            val plan=JSONArray(A12Campaign.plan("E3",false,24,0L).map { it.json() })
            val rows=JSONArray().put(JSONObject().put("index",0).put("state","OBSERVED"))
                .put(JSONObject().put("index",1).put("state","FAIL"))
                .put(JSONObject().put("index",2).put("state","RUNNING").put("missed",true))
                .put(JSONObject().put("index",3).put("state","RUNNING"))
            journal.save(JSONObject().put("id",id).put("state","RUNNING").put("plan",plan).put("attempts",rows))
            val loaded=requireNotNull(journal.load())
            assertEquals("INTERRUPTED",loaded.getString("state"))
            assertFalse(loaded.getBoolean("restored"))
            val saved=loaded.getJSONArray("attempts")
            assertEquals("FAIL",saved.getJSONObject(2).getString("state"))
            assertEquals("INTERRUPTED",saved.getJSONObject(3).getString("state"))
            assertEquals(listOf(3,4),A12Campaign.pending(loaded,false))
            assertEquals(listOf(1,2,3,4),A12Campaign.pending(loaded,true))
            saved.put(JSONObject().put("index",1).put("state","OBSERVED"))
            assertEquals(listOf(2,3,4),A12Campaign.pending(loaded,true))
            assertEquals("FAIL",saved.getJSONObject(1).getString("state"))
            journal.archive()
            assertTrue(java.io.File(dir,"$id.json").exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun crashOnEitherSideOfPartRenameRecoversExactlyOnceAndRejectsDamage() {
        for (renamed in listOf(false,true)) {
            val dir=java.nio.file.Files.createTempDirectory("rotate").toFile()
            try {
                val id=UUID.randomUUID().toString()
                val text=JSONObject().put("id",id).put("part",0).put("build",205)
                    .put("state","RUNNING").put("attempts",JSONArray().put(
                        JSONObject().put("index",0).put("state","FAIL"))).toString()
                val hash=java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
                    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
                val part=java.io.File(dir,"$id-0.json")
                if (renamed) part.writeText(text)
                java.io.File(dir,"latest.json").writeText(text.dropLast(1)+",\"pendingPartHash\":\"$hash\"}")
                val journal=A12Journal(dir)
                repeat(2) {
                    val run=requireNotNull(journal.load())
                    assertEquals(1,run.getInt("part"))
                    assertEquals("FAIL",run.getJSONObject("done").getString("0"))
                    assertEquals(2,journal.history(run).count())
                }
                part.appendText(" ")
                assertTrue(runCatching { journal.history(requireNotNull(journal.load())).count() }
                    .exceptionOrNull() is java.io.IOException)
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun rotationKeepsOldFailuresAndDoesNotReplayVerifiedRows() {
        val dir=java.nio.file.Files.createTempDirectory("a12parts").toFile()
        try {
            val journal=A12Journal(dir)
            val id=UUID.randomUUID().toString()
            val body="x".repeat(1024*1600)
            val rows=JSONArray().put(JSONObject().put("index",0).put("state","OBSERVED").put("report",body))
                .put(JSONObject().put("index",1).put("state","FAIL").put("report",body).put("driver","44"))
            val run=JSONObject().put("id",id).put("build",194).put("state","RUNNING")
                .put("plan",JSONArray(A12Campaign.plan("E3",false,0,0L).map { it.json() })).put("attempts",rows)
            journal.save(run)
            val recovered=requireNotNull(journal.load())
            assertEquals(1,recovered.getInt("part"))
            assertEquals("44",recovered.getString("used"))
            assertEquals(listOf(2,3,4),A12Campaign.pending(recovered,false))
            assertEquals(listOf(1,2,3,4),A12Campaign.pending(recovered,true))
            assertEquals(listOf(2,0),journal.history(recovered).map { it.getJSONArray("attempts").length() }.toList())
            journal.archive()
            assertEquals(2,journal.history(recovered).count())
            val fresh=JSONObject().put("id",UUID.randomUUID().toString()).put("build",195)
            assertEquals(1,journal.history(fresh).count())
        } finally { dir.deleteRecursively() }
    }

    @Test fun numberedPartMustMatchTheOriginalSourceAndRouteOwner() {
        val dir = java.nio.file.Files.createTempDirectory("a12-owner-parts").toFile()
        try {
            val id = UUID.randomUUID().toString()
            val head = JSONObject().put("id",id).put("part",1).put("build",215).put("sourceSha","a".repeat(40))
                .put("surface","TV").put("route","TV").put("secure",true).put("live",false)
                .put("remote",false).put("ownerMode","LOCAL").put("session","session")
            val part = java.io.File(dir,"$id-0.json")
            fun copy() = JSONObject(head.toString()).put("part",0)
            val journal = A12Journal(dir)
            part.writeText(copy().toString())
            assertEquals(2,journal.history(head).count())
            for (altered in listOf(copy().put("sourceSha","b".repeat(40)),copy().put("secure",false),
                copy().put("session","other"))) {
                part.writeText(altered.toString())
                assertTrue(runCatching { journal.history(head).count() }.exceptionOrNull() is java.io.IOException)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun matchedOrderAlternatesAndRemainingCasesAreExplicit() {
        val original=A12Campaign.plan("E4",true,96,2L,0)
        val next=A12Campaign.plan("E4",true,96,2L,1)
        assertEquals(original.take(2).map { it.operation }.reversed(),next.take(2).map { it.operation })
        assertEquals("ADD",original.first().operation)
        assertEquals("DIRECTOR_REPLAY",next.first().operation)
        assertTrue(original.any { it.operation=="DIRECTOR_NATURAL" })
        assertTrue(original.any { it.operation=="DIRECTOR_PAIRS" && it.feedCount==5 })
    }

    @Test fun autoComparisonAlternatesPathsAndSeparatesJitter() {
        val first=A12Campaign.plan(null,false,96,2L)
        val next=A12Campaign.plan(null,false,96,2L,1)
        assertEquals(listOf("BASELINE","QUEUE"),first.filter { it.experiment=="E1" }.map { it.path }.distinct())
        assertEquals(listOf("QUEUE","BASELINE"),next.filter { it.experiment=="E1" }.map { it.path }.distinct())
        assertEquals(listOf("BASELINE","PROGRESSIVE","ACQUISITION"),first.filter { it.experiment=="E2" }.map { it.path })
        val phaseArms=first.filter { it.experiment=="E6" }.groupBy { it.phase }
        assertEquals(8,phaseArms.size)
        for (arms in phaseArms.values) {
            assertEquals(6,arms.size)
            assertEquals(5,arms.filter { it.arm=="PHASE" }.map { it.path }.distinct().size)
            assertEquals("ACQUISITION",arms.single { it.arm=="JITTER" }.path)
        }
        val single=A12Campaign.plan("E6",false,96,2L,selected="ENTRY")
        assertEquals(8,single.size)
        assertTrue(single.all { it.path=="ENTRY" && it.arm=="PHASE" })
    }

    @Test fun automaticScheduleCoversEveryCandidateEvenWithoutIndexedPhasesExceptEntry() {
        val full=A12Campaign.plan(null,false,96,3L)
        assertEquals(CameraCoordinator.Candidate.entries.map { it.name }.toSet(),full.map { it.path }.toSet())
        val noIndex=A12Campaign.plan(null,false,0,3L)
        assertEquals(full.map { it.path }.toSet()-"ENTRY",noIndex.map { it.path }.toSet())
        for (round in 0..2) {
            val matched=A12Campaign.plan("E4",false,0,0L,round).filter { it.arm=="MATCHED" }
            assertEquals(4,matched.size)
            assertEquals(setOf("BASELINE","ACQUISITION"),matched.map { it.path }.toSet())
            assertEquals(matched.take(2).map { it.operation },matched.takeLast(2).map { it.operation })
            assertEquals(setOf(true,false),matched.take(2).map { it.director }.toSet())
            val blocks=A12Campaign.plan("E5",false,96,0L,round).filter { it.arm=="COMPARISON" }.chunked(4)
            assertEquals(3,blocks.size)
            assertEquals(listOf("BASELINE","ADMISSION","REUSE")[round],blocks.first().first().path)
            for (block in blocks) {
                assertEquals(1,block.map { it.path }.distinct().size)
                assertEquals(listOf("BATCH","ADD","REPLACE","RESET"),block.map { it.operation })
                assertEquals(listOf(4,5,5,1),block.map { it.feedCount })
                assertTrue(block.all { it.round==round && it==A12Case.from(it.json()) })
            }
        }
        assertTrue(A12Campaign.plan("E5",false,96,0L,selected="REUSE").all {
            it.path=="REUSE" && it.arm!="COMPARISON"
        })
    }

    @Test fun rapidSelectionRetainsSupersessionAndRetriesOnlyMissingFinalAction() {
        val cases=A12Campaign.plan("E5",false,96,2L)
        val rapid=cases.indexOfFirst { it.operation=="RAPID_APPLY" }
        assertTrue(rapid>0)
        assertEquals("RESET",cases[rapid-1].operation)
        assertEquals("RESET",cases[rapid+1].operation)
        val rows=JSONArray().put(JSONObject().put("index",rapid).put("state","OPEN").put("reason","SUPERSEDED"))
            .put(JSONObject().put("index",rapid).put("state","INTERRUPTED"))
        val run=JSONObject().put("plan",JSONArray(cases.map { it.json() })).put("attempts",rows)
        assertTrue(rapid in A12Campaign.pending(run,false))
        rows.put(JSONObject().put("index",rapid).put("state","OBSERVED"))
        assertFalse(rapid in A12Campaign.pending(run,true))
        assertEquals("SUPERSEDED",rows.getJSONObject(0).getString("reason"))
    }

    @Test fun networkResumeRequiresOneKnownEpochAndReadyPlayback() {
        fun epoch(n: Long, known: Boolean = true) = DefaultNetworkEpochReducer.Snapshot(n,known,n.takeIf { known })
        val gate=A12NetworkResume()
        assertFalse(gate.ready(epoch(1),0,true))
        assertFalse(gate.ready(epoch(2,false),490,true))
        assertFalse(gate.ready(epoch(3),500,true))
        assertFalse(gate.ready(epoch(3),999,true))
        assertFalse(gate.ready(epoch(3),1000,false))
        assertFalse(gate.ready(epoch(3),1001,true))
        assertTrue(gate.ready(epoch(3),1501,true))
    }

    @Test fun networkInterruptedTrialDoesNotQualifyAndRemainsPending() {
        val row=JSONObject().put("index",0).put("state","FAIL").put("timing","Fail")
            .put("continuity","Fail").put("missed",true).put("elapsedNs",500_000_000L)
        val run=JSONObject().put("attempts",JSONArray().put(row)).put("plan",JSONArray().put(JSONObject()))
        A12Campaign.interruptForNetwork(row)
        A12Campaign.recover(run)
        assertEquals("INTERRUPTED",row.getString("state"))
        assertEquals("NETWORK_CHANGED",row.getString("reason"))
        assertFalse(row.has("elapsedNs"))
        assertEquals(listOf(0),A12Campaign.pending(run,false))
    }

    @Test fun startupBreakAtThirdSampleCannotContaminateNextCamera() {
        val baseline=A12StableWindow(0L)
        assertFalse(baseline.sample(1,0,100,110,0,false))
        assertFalse(baseline.sample(502,0,600,610,0,true))
        // #195 delivered a video/audio lifecycle change at +1010ms.
        assertFalse(baseline.sample(1010,0,1100,1090,1,true))
        repeat(20) { assertFalse(baseline.sample(1010,0,1100,1090,1,true)) }
        assertFalse(baseline.sample(1511,0,1600,1590,1,true))
        assertTrue(baseline.sample(2011,0,2100,2090,1,true))
    }

    @Test fun seekRecoveryRequiresFreshAdvancingVideoAndSoundInOneEpoch() {
        val window=A12StableWindow(500)
        assertFalse(window.sample(450,7,100,110,0,true))
        assertFalse(window.sample(900,7,600,590,0,true))
        assertFalse(window.sample(1400,8,1100,1090,0,true))
        assertFalse(window.sample(1900,8,1600,1590,0,true))
        assertFalse(window.sample(2400,8,2100,1590,0,true))
        assertFalse(window.sample(2900,8,2100,2590,0,true))
        assertFalse(window.sample(5000,8,4200,4690,0,true))
        assertFalse(window.sample(5500,8,4700,5190,0,true))
        assertTrue(window.sample(6000,8,5200,5690,0,true))
    }

    @Test fun receiverProgressCannotBeCombinedWithSubmissionEvidence() {
        val window=A12StableWindow(0)
        assertFalse(window.sample(500,1,50,40,1,true))
        assertFalse(window.sample(1000,1,550,540,1,true))
        assertFalse(window.sample(1500,1,950,null,1,true))
        assertFalse(window.sample(2000,1,1450,null,1,true))
        assertFalse(window.sample(2500,1,1950,null,1,false))
        assertFalse(window.sample(3000,1,2450,null,1,true))
        assertFalse(window.sample(3500,1,2950,null,1,true))
        assertTrue(window.sample(4000,1,3450,null,1,true))
    }

    @Test fun lateMotionCannotEraseAContinuityAlarmOrTheDeadlineMiss() {
        val row=JSONObject().put("state","RUNNING").put("intent",2)
        A12StableWindow.fail(row)
        assertEquals("CONTINUITY_BREAK",row.getString("reason"))
        row.put("elapsedNs",3505817968L).put("reason","DEADLINE").put("missed",true)
        A12StableWindow.fail(row)
        assertEquals("FAIL",row.getString("state"))
        assertEquals("Fail",row.getString("continuity"))
        assertEquals("DEADLINE",row.getString("reason"))
        assertEquals(3505817968L,row.getLong("elapsedNs"))
    }

    @Test fun coldIsolationIncludesStartupButNeverSuppressesNaturalDirector() {
        val isolated=A12Campaign.plan(null,false,96,1L).filter(A12Campaign::isolateCold)
        assertEquals(listOf("STARTUP","ADD","REPLACE","BATCH"),isolated.map { it.operation })
        assertTrue(isolated.all { it.experiment=="E3" })
    }

    @Test fun matchedDriverSurvivesResumeAndReorderedOffersWithoutSubstitution() {
        val run=JSONObject()
        assertEquals(44,A12Campaign.matchingDriver(run,listOf(44,5)))
        val resumed=JSONObject(run.toString())
        assertEquals(44,A12Campaign.matchingDriver(resumed,listOf(5,44)))
        assertNull(A12Campaign.matchingDriver(resumed,listOf(5)))
    }

    private fun matchedRow() = JSONObject().put("driver","44").put("actualDriver","44")
        .put("actualHeight",540).put("requestedHeight",540).put("feedCount",2).put("positionMs",30000L)
        .put("map","OFF").put("tower",false).put("origin","COLD")
        .put("networkEpoch",7L).put("programmeHeight",1080).put("thermal",0).put("decoders",1)
        .put("process","WARM").put("speedMilli",1000)
        .put("entryUs",30000000L).put("entryEndUs",31920000L).put("entryFrames",96)
        .put("phaseIndexed",true).put("phaseReady",true).put("actualPhase",0).put("offsetUs",0L)
        .put("report",JSONObject().put("a7",JSONObject().put("category","FRESH_NETWORK")
            .put("senderOnly",false).put("missingAtApply","MASTER").put("bodyHistory","UNSEEN_IN_EPOCH")))

    @Test fun invalidFirstSampleCannotSeedOrPoisonAMatchedReplay() {
        val run=JSONObject().put("matchedPosition",30000L).put("matchedDriver",44)
        val invalid=listOf("UNVERIFIED","UNKNOWN","INSTALLED","MULTIPLE_OR_REMOVAL","OTHER").map { label ->
            matchedRow().apply { getJSONObject("report").getJSONObject("a7").put("category",label) }
        } + listOf(matchedRow().put("origin","UNKNOWN"),matchedRow().put("actualDriver","5"),
            matchedRow().put("actualHeight",360),matchedRow().apply { remove("tower") },
            matchedRow().apply { getJSONObject("report").put("dropped",1) })
        for (row in invalid) {
            assertEquals("UNPAIRED_READINESS",A12Campaign.matchedGap(run,row,false,false))
            assertFalse(run.has("matchedInputs"))
        }
        assertNull(A12Campaign.matchedGap(run,matchedRow(),false,false))
        val resumed=JSONObject(run.toString())
        val refetch=matchedRow().put("origin","REFETCH")
        refetch.getJSONObject("report").getJSONObject("a7").put("bodyHistory","REFETCH")
        assertEquals("UNPAIRED_READINESS",A12Campaign.matchedGap(resumed,refetch,false,false))
        assertNull(A12Campaign.matchedGap(resumed,matchedRow(),false,false))
    }

    @Test fun matchedReplayRejectsSeekDriftWarmReadinessAndUnknownOwnerPosition() {
        val run=JSONObject().put("matchedPosition",30000L).put("matchedDriver",44)
        val row=matchedRow()
        val a7=row.getJSONObject("report").getJSONObject("a7")
        assertNull(A12Campaign.matchedGap(run,row,false,false))
        assertEquals("UNPAIRED_POSITION",A12Campaign.matchedGap(run,row,true,false))
        assertEquals("UNPAIRED_POSITION",A12Campaign.matchedGap(run,row,false,true))
        row.put("positionMs",31000L)
        assertEquals("UNPAIRED_POSITION",A12Campaign.matchedGap(run,row,false,false))
        row.put("positionMs",30003L)
        a7.put("category","PREPARED")
        assertEquals("UNPAIRED_READINESS",A12Campaign.matchedGap(run,row,false,false))
        a7.put("category","FRESH_NETWORK")
        row.put("actualHeight",360)
        assertEquals("UNPAIRED_READINESS",A12Campaign.matchedGap(run,row,false,false))
    }

    @Test fun compareResidentAndMetadataAtTheSameObservedEntryAndProgrammeConditions() {
        val baseline = matchedRow()
        val key = requireNotNull(A12Campaign.residentPairKey(baseline))
        val withinFrame = JSONObject(baseline.toString()).put("positionMs",30010L).put("offsetUs",10000L)
        assertEquals(key,A12Campaign.residentPairKey(withinFrame))
        assertNull(A12Campaign.residentPairKey(JSONObject(baseline.toString()).put("offsetUs",1L)))
        assertNull(A12Campaign.residentPairKey(JSONObject(baseline.toString()).apply { remove("networkEpoch") }))
        assertTrue(key != A12Campaign.residentPairKey(JSONObject(baseline.toString()).put("networkEpoch",8L)))
        assertTrue(key != A12Campaign.residentPairKey(JSONObject(baseline.toString()).put("programmeHeight",720)))
    }

    @Test fun aSelectedSetupPhaseMustStillBePresentAtApply() {
        val row = JSONObject()
        val window = Triple(30000000L,31920000L,96)
        assertTrue(A12Campaign.recordEntryAtIntent(row,30010L,window,expectedPhase=0,expectedFrames=96))
        row.put("positionMs",30010L)
        assertEquals(0,A12Campaign.verifiedDispatchPhase(row))
        assertFalse(A12Campaign.recordEntryAtIntent(row,30020L,window,expectedPhase=0,expectedFrames=96))
        row.put("positionMs",30020L)
        assertEquals(1,row.getInt("actualPhase"))
        assertFalse(row.getBoolean("phaseReady"))
        assertNull(A12Campaign.verifiedDispatchPhase(row))
        assertFalse(A12Campaign.recordEntryAtIntent(row,30020L,null,expectedPhase=0,expectedFrames=96))
        assertFalse(row.has("entryUs"))
    }

    @Test fun naturalCoverageRequiresWitnessedDriversAndSeparatesPartialPublication() {
        assertEquals("ELIGIBILITY_UNOBSERVED",A12Campaign.naturalGap("","44"))
        assertEquals("CAMERA_MISMATCH",A12Campaign.naturalGap("44,5","4"))
        assertEquals("PARTIAL_COVERAGE_PENDING",A12Campaign.naturalGap("44,5","44"))
        assertNull(A12Campaign.naturalGap("44,5","5,44"))
    }
}
