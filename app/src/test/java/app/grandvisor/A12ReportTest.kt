package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private val journalIds = java.util.concurrent.atomic.AtomicLong(998877L)

class A12ReportTest {
    @Test fun rollingExportIsBoundedAndCarriesOnlyApprovedSampleFields() {
        val samples = JSONArray()
        repeat(62) { samples.put(JSONObject().put("ready",it).put("confirmed",true).put("url","private")) }
        val row = JSONObject().put("soak",samples).put("promotions",samples)
        val soak = requireNotNull(A12Report.rollingSamples(row,"soak"))
        assertEquals(60,soak.length())
        assertEquals(59,soak.getJSONObject(59).getInt("ready"))
        assertEquals(1,soak.getJSONObject(0).length())
        val upgrades = requireNotNull(A12Report.rollingSamples(row,"promotions"))
        assertEquals(10,upgrades.length())
        assertTrue(upgrades.getJSONObject(0).getBoolean("confirmed"))
        assertEquals(1,upgrades.getJSONObject(0).length())
    }

    @Test fun progressiveQualificationUsesTheSubmittedReaderAcrossSameParentRetries() {
        fun reader(id: String, status: String) = JSONObject().put("reader", id).put("intent", 9)
            .put("group", 4).put("epoch", 3).put("status", status)
        val report = JSONObject().put("intent", 9)
            .put("a7", JSONObject().put("senderOnly", false))
            .put("cameraQueue", JSONObject().put("group", 4))
            .put("submittedProgressiveEpoch", 3)
            .put("progressiveReaders", JSONArray().put(reader("old", "CONSUMED_BEFORE_EOF"))
                .put(reader("actual", "CONSUMED_AFTER_EOF")))
        val row = JSONObject().put("initiated", true).put("intent", 9)
            .put("experiment", "E2").put("report", report)
        val run = JSONObject().put("route", "PHONE").put("attempts", JSONArray().put(row))
        A12ProgressiveDelivery.checkpoint(run)
        assertEquals("SUBMITTED_READER_UNAVAILABLE", row.getString("progressiveDelivery"))
        report.put("submittedProgressiveReader", "actual")
        A12ProgressiveDelivery.checkpoint(run)
        assertEquals("CONSUMED_AFTER_EOF", row.getString("progressiveDelivery"))
        run.put("secure", true)
        A12ProgressiveDelivery.checkpoint(run)
        assertEquals("PROTECTED_PREFIX_UNAVAILABLE", row.getString("progressiveDelivery"))
    }

    @Test fun progressiveSummarySeparatesMissingStagesFromDeclinedAdoptions() {
        val events = JSONArray()
        for (step in listOf("prefixStageWindowMiss", "prefixStageWindowMiss", "prefixStageAdoptionDeclined",
            "prefixStageFallback", "prefixStageBound")) {
            events.put(JSONObject().put("step", step))
        }
        val row = attempt().put("experiment", "E2")
            .put("report", JSONObject().put("events", events))
        val run = JSONObject().put("attempts", JSONArray().put(row))
        val summary = A12Report.summary(run)
        assertTrue(summary.contains("bound 1 · no matching stage 2 · adoption declined 1 · unclassified legacy fallbacks 1"))
    }

    @Test fun retainedAtlasExportKeepsOnlyValidatedNumericCrops() {
        val rect = JSONArray(listOf(0,0,960,540))
        val packet = JSONObject().put("lanes","10:0").put("atlasWidth",960).put("atlasHeight",540)
            .put("sampledRects",JSONArray().put(rect)).put("secret","private")
        val clean = requireNotNull(A12Report.matchedAtlas(packet))
        assertTrue(!clean.has("secret"))
        assertEquals(null,A12Report.matchedAtlas(packet.put("lanes","10:1")))
        assertEquals(null,A12Report.matchedAtlas(packet.put("lanes","10:0,10:0")))
        rect.put(0,1)
        assertEquals(null,A12Report.matchedAtlas(packet.put("lanes","10:0")))
        assertEquals(0,clean.getJSONArray("sampledRects").getJSONArray(0).getInt(0))
    }

    @Test fun combinedManifestSeparatesLegacyPhasesAndRejectsUnstructuredDetails() {
        val suite=CameraSuite(CameraOutput(CameraOutput.Route.PHONE,false,false,false),42)
        suite.record(CameraSuite.Phase.COLD,"OBSERVED","https://private.example/test")
        val raw=suite.manifest("STOPPED",1,2).put("attempts",JSONArray().put("E3"))
        val exported=A12Report.cameraManifest(raw)
        assertEquals("STOPPED",exported.getString("state"))
        assertEquals(2L,exported.getLong("interruptions"))
        assertEquals("INCOMPLETE",exported.getString("coverage"))
        assertEquals("OBSERVED",exported.getJSONArray("steps").getJSONObject(0).getString("status"))
        assertEquals("NO_EVIDENCE",exported.getJSONObject("coldByController").getJSONObject("DIRECTOR").getString("verdict"))
        assertTrue(!exported.has("attempts") && !exported.toString().contains("private.example"))
        assertEquals(exported.toString(),A12Report.cameraManifest(exported).toString())
    }

    @Test fun skippedCombinedHandoffReportsTheExactBoundary() {
        val handoff = JSONObject().put("state","SKIPPED_OWNER_OR_RESTORATION")
            .put("stopReason","UNSTABLE_CAMERA_SUITE_HANDOFF")
        val run = JSONObject().put("a11",handoff)
        assertTrue(A12Report.summary(run).contains("A–F stop · UNSTABLE_CAMERA_SUITE_HANDOFF"))
    }

    @Test fun combinedResultsRetainFailedA12RecoveryAlongsideTheFollowUp() {
        val run = JSONObject().put("state", "INTERRUPTED").put("stopReason", "UNSTABLE_RECOVERY")
            .put("a11", JSONObject().put("state", "FINISHED"))
        val summary = A12Report.summary(run)
        assertTrue(summary.contains("A12 stop · UNSTABLE_RECOVERY"))
        assertTrue(summary.contains("A–F · FINISHED"))
    }

    private val start = 9_010_000_000_000_000L
    private fun attempt() = JSONObject().put("intent",1).put("intentNs",start).put("prepNs",0)
        .put("feedCount",1).put("initiated",true).put("experiment","E3").put("index",0)
    private fun receipt(ns: Long) = JSONObject().put("id",1).put("intent",1).put("clock","MONOTONIC")
        .put("tapMonotonicNs",start+1).put("firstMovingNs",start+2).put("confirmedMovingNs",start+ns)
        .put("requestedSources",JSONArray().put("main"))
        .put("firstMovingCodecEpoch",1).put("firstMovingAtlasGeneration",2)
        .put("firstMovingFrameByFeed",JSONObject().put("main",JSONObject()
            .put("firstNs",start+2).put("secondNs",start+ns).put("codecEpoch",1).put("atlasGeneration",2)))
        .put("firstMovingCodecPtsUs",0).put("confirmedMovingCodecPtsUs",1)
        .put("frameEvidenceScope","EGL_COMPOSITOR_TIMESTAMP").put("outcome","MOVING_REQUESTED_ATLAS")
        .put("switchTiming",JSONObject().put("intent",1))
        .put("a7",JSONObject().put("intent",1).put("category","FRESH_NETWORK").put("senderOnly",false)
            .put("continuityObserved",true))

    private fun transfer(category: String = "FRESH_NETWORK", missing: String = "MASTER",
                         history: String = "UNSEEN_IN_EPOCH", source: String? = null) =
        receipt(150_000_000L).apply {
            getJSONObject("a7").put("category",category).put("bodyHistory",history)
                .put("missingAtApply",missing).put("coldCamera",missing=="MASTER")
            val reads = JSONArray()
            for (role in listOf("MASTER","VIDEO_PLAYLIST","INIT","VIDEO")) {
                val read = JSONObject().put("lane",1).put("role",role).put("completed",true).put("bytes",2048)
                if (role=="VIDEO" && source!=null) read.put("source",source)
                else read.put("requestId",reads.length()+1).put("bodyHistory",history)
                reads.put(read)
            }
            // Reuse on the existing programme lane cannot taint the new camera.
            reads.put(JSONObject().put("lane",0).put("role","VIDEO").put("source","JOINED"))
            getJSONObject("switchTiming").put("atIntent",JSONObject().put("visibleCount",1).put("incomingCount",1))
                .put("reads",reads)
        }

    @Test fun mixedLanesKeepTransferOriginsAndReportMissingFinalMotion() {
        for (complete in listOf(true,false)) {
            val report=receipt(600L)
            report.getJSONArray("requestedSources").put("ant").put("had")
            val windows=report.getJSONObject("firstMovingFrameByFeed")
            windows.put("ant",JSONObject(windows.getJSONObject("main").toString()).put("secondNs",start+200))
            if (complete) windows.put("had",windows.getJSONObject("main"))
            fun body(i:Int)=JSONObject().put("role","VIDEO").put("lane",i).put("bytes",100).put("completed",true)
            report.getJSONObject("switchTiming")
                .put("atIntent",JSONObject().put("visibleCount",1).put("incomingCount",2).put("incomingMask",6))
                .put("reads",JSONArray().put(body(2).put("requestId",31)).put(body(1).put("source","JOINED")))
            val row=attempt().put("feedCount",3)
            A12Report.observe(row,report)
            val evidence=row.getJSONObject("report")
            assertEquals(200L,evidence.getLong("firstIncomingMotionNs"))
            assertEquals(if (complete) 600L else -1L,evidence.optLong("lastIncomingMotionNs",-1))
            val feeds=evidence.getJSONArray("feeds")
            assertEquals("JOINED",feeds.getJSONObject(1).getJSONArray("videoOrigins").getString(0))
            assertEquals("NETWORK",feeds.getJSONObject(2).getJSONArray("videoOrigins").getString(0))
            assertEquals("MULTIPLE_OR_REMOVAL",row.getString("origin"))
        }
    }

    @Test fun replacementUsesExactProducerLaneAndRejectsAmbiguousOrder() {
        val timing=A4SwitchTiming(1L,2L)
        timing.installed(linkedSetOf("main","new","kept"),setOf("main","old","kept"),listOf("main","old","kept"))
        timing.verifyLaneOrder(listOf("main","new","kept"))
        val signal=transfer()
        val reads=signal.getJSONObject("switchTiming")
        reads.put("atIntent",timing.snapshot().getJSONObject("atIntent"))
        val first=attempt().put("prepNs",0L)
        A12Report.observe(first,signal)
        assertEquals("COLD",first.getString("origin"))
        timing.verifyLaneOrder(listOf("main","kept","new"))
        reads.put("atIntent",timing.snapshot().getJSONObject("atIntent"))
        val second=attempt().put("prepNs",0L)
        A12Report.observe(second,signal)
        assertEquals("UNKNOWN",second.getString("origin"))
    }

    @Test fun preparationOriginsAreIndependentOfRequestedArmAndPreservedInCoverage() {
        val rows = JSONArray()
        val origins = listOf("COLD","METADATA_AT_APPLY","REFETCH","JOINED","PREWORK","BODY_RESIDENT")
        val signals = listOf(transfer(),transfer(missing="VIDEO"),transfer(history="REFETCH"),
            transfer(source="JOINED"),transfer(),transfer(category="PREPARED",source="CACHE"))
        for ((i,signal) in signals.withIndex()) {
            val row = attempt().put("arm","COLD").put("index",i).put("session","s$i")
                .put("prepNs",if (i==4) 1L else 0L)
            A12Report.observe(row,signal)
            assertEquals(origins[i],row.getString("origin"))
            assertEquals(if (i==0) "OBSERVED" else "OPEN",row.getString("state"))
            assertEquals(if (i==2) "REFETCH" else "UNSEEN_IN_EPOCH",
                row.getJSONObject("report").getJSONArray("reads").getJSONObject(0).getString("bodyHistory"))
            rows.put(row)
        }
        val run = JSONObject().put("attempts",rows)
        val detail = A12Coverage(run).apply { include(run) }.detail()
        assertEquals(origins.size,detail.length())
        for (i in origins.indices) {
            assertEquals(origins[i],detail.getJSONObject(i).getString("origin"))
            assertEquals(1,detail.getJSONObject(i).getInt("initiated"))
        }
        assertTrue(A12Report.summary(run).contains("Origin COLD · 1 initiated"))
    }

    @Test fun truncatedOrIncompleteNetworkReceiptsCannotEstablishCold() {
        val partial = transfer()
        partial.getJSONObject("switchTiming").getJSONArray("reads").getJSONObject(0).put("completed",false)
        val truncated = transfer()
        truncated.getJSONObject("switchTiming").put("dropped",1)
        for (report in listOf(partial,truncated)) {
            val row = attempt().put("arm","COLD")
            A12Report.observe(row,report)
            assertTrue(row.getString("origin")!="COLD")
            assertEquals("OPEN",row.getString("state"))
        }
    }

    @Test fun residentSubmissionAtThePreparedLimitIsReportedAsLate() {
        val row = attempt().put("arm","RESIDENT")
        val report = transfer(category="PREPARED",source="CACHE")
            .put("confirmedMovingNs",start+300_000_000L).put("frameEvidenceScope","TEXTURE_VIEW_SWAP_SUBMISSION")
        A12Report.observe(row,report)
        assertEquals("FAIL",row.getString("state"))
        assertTrue(A12Report.summary(JSONObject().put("attempts",JSONArray().put(row))).contains("Already late at submission · 1"))
    }

    @Test fun receiverEvidenceDoesNotInheritSenderReadinessOrReceiptLatency() {
        val row = attempt()
        val report = transfer(category="PREPARED",source="CACHE").put("receiver",
            JSONObject().put("senderReceiptNs",start+1_500_000_000L).put("receiverMotionNs",400_000_000L))
        A12Report.observe(row,report)
        assertEquals("OWNER_UNVERIFIED",row.getString("origin"))
        assertEquals("OPEN",row.getString("state"))
        assertTrue(!A12Report.summary(JSONObject().put("attempts",JSONArray().put(row))).contains("over 800000000 ns"))
    }

    @Test fun everySurfaceOwnerProtectionAndPlaybackModeHasAnIndependentCell() {
        val coverage = A12Coverage(JSONObject())
        var id = 0
        for (surface in listOf("MOBILE","TV")) {
            for (route in listOf(if (surface=="TV") "TV" else "PHONE","GRANDVISOR","GOOGLE")) {
                for (secure in listOf(false,true)) for (live in listOf(false,true)) {
                    val row = attempt().put("state","FAIL").put("session","session${++id}")
                    val run = JSONObject().put("id",id.toString()).put("route",route).put("surface",surface)
                        .put("secure",secure).put("live",live).put("attempts",JSONArray().put(row))
                    assertTrue(coverage.include(run))
                    val name = "$surface $route " + (if (secure) "protected" else "clear") + (if (live) " live" else " replay")
                    val grid = coverage.matrix()
                    assertEquals("Fail",grid.getJSONObject(name).getString("E3"))
                    assertEquals(id,grid.keys().asSequence().count { grid.getJSONObject(it).getString("E3")=="Fail" })
                }
            }
        }
        assertEquals(24,coverage.detail().length())
    }

    @Test fun partialDirectorAtlasCannotPassOrHideLateDisplay() {
        for (time in listOf(400_000_000L,701_000_000L)) {
            val a=attempt().put("feedCount",3)
            A12Report.observe(a,receipt(time))
            assertEquals("INCOMPLETE_FEEDS",a.getString("evidence"))
            assertEquals(if(time<700_000_000L) "Open" else "Fail",a.getString("timing"))
            assertTrue(!a.has("elapsedNs"))
        }
    }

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

    @Test fun backgroundAssessmentKeepsTheOriginalDeadlineAndOnlyInstallsEvidence() = kotlinx.coroutines.runBlocking {
        val original = receipt(150_000_000L)
        val localContext = JSONObject().put("owner", "current")
        val row = attempt().put("prepNs", 550_000_000L).put("ownerContext", localContext)
        val expected = attempt().put("prepNs", 550_000_000L)
        A12Report.observe(expected, original)
        A12Report.observeWhilePlaying(row, original)

        assertSame(localContext, row.getJSONObject("ownerContext"))
        for (key in listOf("state", "reason", "timing", "origin", "elapsedNs", "intentNs"))
            assertEquals(expected.get(key), row.get(key))
        val firstEvidence = row.getJSONObject("report")
        A12Report.observeWhilePlaying(row, receipt(100_000_000L))
        assertSame(firstEvidence, row.getJSONObject("report"))
        assertEquals("FAIL", row.getString("state"))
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
        val id = journalIds.getAndIncrement()
        A12Trace.event(id,"https://example.invalid/")
        repeat(130) { A12Trace.event(id,"queue",it.toLong()) }
        val trace = requireNotNull(A12Trace.snapshot(id))
        assertEquals(128,trace.getJSONArray("events").length())
        assertEquals(3,trace.getInt("dropped"))
        assertTrue(!trace.toString().contains("example"))
    }

    @Test fun staleReceiverCannotFailAnotherIntent() {
        for (key in listOf("switchTiming","a7")) {
            val row = attempt()
            val report = receipt(50_000_000).put("receiver", JSONObject()
                .put("senderReceiptNs",start+2_000_000_000L)
                .put("receiverMotionNs",900_000_000L).put("videoDecoders",2))
            report.getJSONObject(key).put("intent",2)
            A12Report.observe(row,report)
            assertEquals("OPEN",row.getString("state"))
            assertEquals("INTENT_MISMATCH",row.getString("evidence"))
            assertTrue(!row.has("upperBoundNs"))
        }
    }

    @Test fun journalEvictionAndLateCallbackCannotAppearComplete() {
        val base=journalIds.getAndAdd(33)
        repeat(33) { A12Trace.event(base+it,"acquire") }
        assertTrue(requireNotNull(A12Trace.snapshot(base)).getInt("dropped")>0)
        A12Trace.event(base,"late")
        assertTrue(requireNotNull(A12Trace.snapshot(base)).getInt("dropped")>0)
    }

    @Test fun mismatchedOrUnorderedReceiverCannotFailCurrentEdit() {
        for ((key,value) in listOf("intent" to 2L,"layoutRevision" to 0L,"senderDispatchNs" to start-1,
            "senderDispatchNs" to start+2_000_000_001L)) {
            val row=attempt()
            val pair=JSONObject().put("intent",1).put("layoutRevision",3).put("senderDispatchNs",start+100)
                .put("senderReceiptNs",start+2_000_000_000L).put("receiverMotionNs",900_000_000L)
                .put("videoDecoders",2).put(key,value)
            A12Report.observe(row,receipt(50_000_000).put("receiver",pair))
            assertTrue(!row.has("upperBoundNs"))
            assertEquals("OPEN",row.getString("state"))
            assertEquals("RECEIVER_IDENTITY_OR_CLOCK",row.getString("evidence"))
        }
    }

    @Test fun upperBoundIncludesTransportWithoutClaimingReceiverPresentation() {
        val row = attempt()
        val pair = JSONObject().put("intent",1).put("layoutRevision",3).put("senderDispatchNs",start+100).put("senderReceiptNs",start+2_000_000_000L)
            .put("receiverFirstNs",150_000_000L).put("receiverMotionNs",200_000_000L)
            .put("firstPtsUs",1L).put("nextPtsUs",40_001L)
            .put("audioEnabled", true).put("audioEvidence", "CONFIGURATION_ONLY")
        val report = receipt(50_000_000).put("receiver",pair)
        A12Report.observe(row,report)
        assertEquals("OPEN",row.getString("state"))
        assertEquals(2_000_000_000L,row.getLong("upperBoundNs"))
        assertEquals("CONFIGURATION_ONLY", row.getJSONObject("report").getJSONObject("receiver").getString("audioEvidence"))
        assertTrue(!row.has("elapsedNs"))
        pair.put("receiverMotionNs",700_000_000L)
        val late = attempt()
        A12Report.observe(late,report)
        assertEquals("FAIL",late.getString("state"))
        pair.put("receiverMotionNs",2_001_000_000L)
        val invalid = attempt()
        A12Report.observe(invalid,report)
        assertEquals("OPEN",invalid.getString("state"))
        assertEquals("RECEIVER_MOTION_PAIR",invalid.getString("evidence"))
        assertEquals(2_000_000_000L,invalid.getLong("upperBoundNs"))
        val malformed = attempt()
        A12Report.observe(malformed, report.put("receiver", "malformed"))
        assertEquals("RECEIVER_IDENTITY_OR_CLOCK",malformed.getString("evidence"))
        assertTrue(!malformed.has("elapsedNs"))
    }

    @Test fun backgroundAssessmentPreservesSubmissionTimestamp() = kotlinx.coroutines.runBlocking {
        val row = attempt()
        A12Report.observeWhilePlaying(row, receipt(100_000_000L)
            .put("frameEvidenceScope", "TEXTURE_VIEW_SWAP_SUBMISSION"))
        assertEquals(100_000_000L, row.getLong("submissionNs"))
        assertTrue(!row.has("elapsedNs"))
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

    @Test fun unchangedExportReusesVerifiedSnapshotAcrossReloadButChangedAndLostEvidenceRecover() {
        val folder=java.nio.file.Files.createTempDirectory("a12-dedup").toFile()
        try {
            val saved=mutableListOf<ByteArray>()
            val checkpoint=JSONObject().put("id",java.util.UUID.randomUUID().toString())
                .put("surface","MOBILE").put("route","PHONE").put("build",199)
                .put("state","INTERRUPTED").put("attempts",JSONArray())
            fun export(input:JSONObject):Int {
                val run=JSONObject(input.toString())
                return BenchmarkPublication.a12Snapshot(folder,{ output ->
                    A12Report.writeArchive(output,run,sequenceOf(run))
                },{ size,matches ->
                    saved.indices.reversed().firstOrNull { index ->
                        val bytes=saved[index]
                        bytes.size.toLong()==size && bytes.inputStream().use(matches)
                    }
                }) { snapshot ->
                    saved.add(snapshot.readBytes())
                    saved.lastIndex
                }
            }
            assertEquals(0,export(checkpoint))
            assertEquals(0,export(checkpoint))
            assertEquals(1,saved.size)
            checkpoint.put("state","FINISHED")
            assertEquals(1,export(checkpoint))
            assertEquals(1,export(checkpoint))
            // Same length and file name are insufficient if even the last
            // byte of the central directory has changed.
            val stored=saved.last()
            stored[stored.lastIndex]=(stored.last().toInt() xor 1).toByte()
            assertEquals(2,export(checkpoint))
            assertEquals(2,export(checkpoint))
            saved.clear()
            assertEquals(0,export(checkpoint))
            assertTrue(folder.listFiles().orEmpty().isEmpty())
        } finally { folder.deleteRecursively() }
    }

    @Test fun contractionExportCarriesSanitizedExpectedAndObservedWindowIds() {
        for (route in listOf("PHONE", "TV")) for (secure in listOf(false, true)) for (live in listOf(false, true)) {
            val id = java.util.UUID.randomUUID().toString()
            val row = attempt().put("operation", "REMOVE").put("expectedRemovedIds", JSONArray(listOf(2)))
            val signal = receipt(100_000_000L).put("removal", JSONObject()
                .put("before", JSONArray(listOf(1, 2))).put("removed", JSONArray(listOf(2)))
                .put("visible", JSONArray(listOf(1))).put("privateData", "https://private.example"))
            A12Report.observe(row, signal)
            val run = JSONObject().put("id", id).put("route", route)
                .put("surface", if (route == "PHONE") "MOBILE" else "TV")
                .put("secure", secure).put("live", live).put("remote", false).put("ownerMode", "LOCAL")
                .put("attempts", JSONArray().put(row))
            val out = java.io.ByteArrayOutputStream()
            A12Report.writeArchive(out, run, sequenceOf(run))
            java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.first { it.name.endsWith("/events-0.jsonl") }
                val result = JSONObject(zip.readBytes().decodeToString())
                assertEquals("[2]", result.getJSONArray("expectedRemovedIds").toString())
                val removal = result.getJSONObject("report").getJSONObject("removal")
                assertEquals("[1,2]", removal.getJSONArray("before").toString())
                assertEquals("[2]", removal.getJSONArray("removed").toString())
                assertEquals("[1]", removal.getJSONArray("visible").toString())
                assertTrue(!removal.has("privateData"))
            }
        }
    }

    @Test fun exportedManifestCarriesTheSourceCommitForTheMeasuredRoute() {
        val id = java.util.UUID.randomUUID().toString()
        val sha = "a".repeat(40)
        val run = JSONObject().put("id",id).put("surface","TV").put("route","TV")
            .put("live",false).put("secure",true).put("remote",false).put("ownerMode","LOCAL")
            .put("build",215).put("sourceSha",sha).put("attempts",JSONArray())
        val out = java.io.ByteArrayOutputStream()
        A12Report.writeArchive(out,run,sequenceOf(run))
        java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            var manifest: JSONObject? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "runs/$id-0/manifest.json") {
                    manifest = JSONObject(zip.readBytes().decodeToString())
                    break
                }
            }
            assertEquals(sha, requireNotNull(manifest).getString("sourceSha"))
            assertEquals("LOCAL", manifest.getString("ownerMode"))
            assertTrue(manifest.getBoolean("secure"))
        }
    }

    @Test fun lookupFailureStillPublishesAndCleansTemporarySnapshot() {
        val folder=java.nio.file.Files.createTempDirectory("a12-dedup").toFile()
        try {
            for (error in listOf(java.io.IOException(), SecurityException(), IllegalArgumentException())) {
                val result = BenchmarkPublication.a12Snapshot<Int>(folder,{ it.write(7) },
                    { _,_ -> throw error }) { it.readBytes().single().toInt() }
                assertEquals(7,result)
                assertTrue(folder.listFiles().orEmpty().isEmpty())
            }
        } finally { folder.deleteRecursively() }
    }
}
