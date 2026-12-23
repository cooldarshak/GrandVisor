package app.grandvisor

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import app.grandvisor.PlanA31OwnerTrace.Effect
import app.grandvisor.tiled.ArchiveBufferPolicy
import app.grandvisor.tiled.AvcHlsSegments
import android.net.Uri
import org.robolectric.Shadows.shadowOf
import android.os.SystemClock
import android.provider.MediaStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipFile

/** Drive the actual writer, readback, private journal and export recovery. */
@RunWith(RobolectricTestRunner::class)
class PlanA31PublicationTest {
    private val app:Context get() = RuntimeEnvironment.getApplication()

    private fun PlanA31OwnerTrace.OperationCapture.archive(effect: Effect, enter: Boolean = false,
        lane: String = "PREFETCH", native: Boolean = true, owner: Long = 1L,
        generation: Long = 3L, ticket: Long = 7L) {
        record(owner, "archive.admit", generation, ticket, true, native, native, !native,
            lane + if (enter) "_ENTER" else "_TRY_CLAIM", if (native) "NONE" else "NATIVE_REFUSED", effect)
    }

    @Test fun transportTimingRequiresDistinctConsumedNativePlans() {
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val receipt = AvcHlsSegments.TimingReceipts()
        val summary: JSONObject
        try {
            receipt.consumed(null)
            receipt.consumed(null)
        } finally { summary = capture.finish() }
        assertEquals(0, summary.getInt("findings"))
        assertEquals(2, summary.getJSONObject("operations").getJSONObject("archive.avc.timing")
            .getJSONObject("AVC_GOP_PLAN").getInt("consumed"))
        val invalid = PlanA31OwnerTrace.OperationCapture()
        for ((op, route) in listOf("timing" to "AVC_GOP_PLAN", "phase_rows" to "AVC_PHASE_ROWS",
            "stitch" to "AVC_VIDEO_QUEUE", "planes" to "AVC_I420_POOL")) {
            fun record(ticket: Long, path: String, used: Boolean) =
                invalid.record(1, "archive.avc.$op", 2, ticket, true, true, used, false, path, "NONE")
            record(1, route, true)
            record(1, route, true)
            record(2, route, false)
            record(3, "UNRELATED", true)
        }
        assertEquals(12, invalid.finish().getInt("findings"))
    }

    @Test fun archiveWaitsRetainTheirQueueAndCannotReattachNativeAuthority() {
        val capture = PlanA31OwnerTrace.OperationCapture()
        capture.archive(Effect.QUEUED, enter = true)
        capture.archive(Effect.WAIT)
        capture.archive(Effect.WAIT)
        capture.archive(Effect.ACTIVE)
        capture.archive(Effect.QUEUED, enter = true, lane = "FOREGROUND", ticket = 8)
        capture.archive(Effect.WAIT, lane = "FOREGROUND", ticket = 8, native = false)
        capture.archive(Effect.ACTIVE, lane = "FOREGROUND", ticket = 8, native = false)
        val report = capture.finish()
        assertEquals(0, report.getInt("findings"))
        assertEquals(0, report.getInt("unmatchedArchiveClaims"))
        val grants = report.getJSONObject("nativeArchiveGrantsByRoute")
        assertEquals(1, grants.length())
        assertEquals(1, grants.getInt("PREFETCH_TRY_CLAIM"))
        assertEquals(2, report.getJSONObject("operations").getJSONObject("archive.admit")
            .getJSONObject("FOREGROUND_TRY_CLAIM").getInt("reference"))

        for (first in listOf(Effect.FULL, Effect.CLOSED, Effect.ACTIVE, Effect.QUEUED)) {
            val conflict = PlanA31OwnerTrace.OperationCapture()
            conflict.archive(first, enter = true)
            conflict.archive(Effect.ACTIVE, lane = if (first == Effect.QUEUED) "FOREGROUND" else "PREFETCH")
            val rejected = conflict.finish()
            assertEquals(1, rejected.getInt("findings"))
            assertFalse(rejected.getJSONObject("nativeArchiveGrantsByRoute").has("PREFETCH_TRY_CLAIM"))
        }
        val retired = PlanA31OwnerTrace.OperationCapture()
        retired.archive(Effect.QUEUED, enter = true)
        retired.archive(Effect.WAIT, native = false)
        retired.archive(Effect.ACTIVE)
        retired.archive(Effect.CLOSED, native = false)
        retired.archive(Effect.WAIT, native = false)
        assertEquals(2, retired.finish().getInt("findings"))
        assertEquals(0, retired.finish().getJSONObject("nativeArchiveGrantsByRoute").length())
    }

    @Test fun archiveCaptureStartingInsideAWaitDoesNotGrantOrFailAnUnobservedEntry() {
        val capture = PlanA31OwnerTrace.OperationCapture()
        capture.archive(Effect.QUEUED, enter = true, owner = 2)
        capture.archive(Effect.QUEUED, enter = true, generation = 4)
        capture.archive(Effect.QUEUED, enter = true, ticket = 8)
        capture.archive(Effect.WAIT)
        capture.archive(Effect.ACTIVE)
        val report = capture.finish()
        assertEquals(5, report.getInt("recorded"))
        assertEquals(2, report.getInt("unmatchedArchiveClaims"))
        assertEquals(0, report.getInt("findings"))
        assertEquals(0, report.getJSONObject("nativeArchiveGrantsByRoute").length())
        assertFalse(report.getJSONObject("operations").getJSONObject("archive.admit").has("PREFETCH_TRY_CLAIM"))

        val contradictory = PlanA31OwnerTrace.OperationCapture()
        contradictory.archive(Effect.ACTIVE)
        contradictory.archive(Effect.ACTIVE)
        contradictory.archive(Effect.QUEUED, enter = true)
        assertEquals(2, contradictory.finish().getInt("findings"))
        assertEquals(1, contradictory.finish().getInt("unmatchedArchiveClaims"))
    }

    @Test fun mediaEffectsNeverReceiveNativeCreditAndSchedulingKeepsFallbackIdentity() {
        val owner = PlanA31OwnerTrace.Owner()
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val report = try {
            owner.mediaFrame(3, 91, true)
            owner.mediaFrame(3, -1, false)
            owner.schedule(3, 7, 1, true, true)
            owner.schedule(3, 8, 2, true, false)
            owner.schedule(3, 9, 2, false, false)
            val demand = ArchiveBufferPolicy.NativeDemand(3000, 30_000, 1f, true, 3000)
            assertEquals(0, ArchiveBufferPolicy.demandWarmLimit(2, 0,
                demand, 3000, true, trace = owner, generation = 3, group = 10))
            assertEquals(1, ArchiveBufferPolicy.demandWarmLimit(1, 1,
                demand, 3000, true, trace = owner, generation = 3, group = 11))
            assertEquals(2, ArchiveBufferPolicy.demandWarmLimit(2, 2,
                null, 3000, true, trace = owner, generation = 3, group = 12))
            owner.render("hud.draw",0,1)
            capture.finish()
        } finally { capture.finish() }
        assertEquals(0,report.getInt("findings"))
        val operations = report.getJSONObject("operations")
        val media = operations.getJSONObject("platform.media")
        assertEquals(1,media.length())
        val frame = media.getJSONObject("MEDIA3_COMPOSED_FRAME")
        assertEquals(1,frame.getInt("records"))
        assertEquals(0,frame.getInt("consumed"))
        assertEquals(0,frame.getInt("reference"))
        val limits = operations.getJSONObject("archive.schedule")
        assertEquals(1,limits.getJSONObject("WARM_LIMIT").getInt("consumed"))
        assertEquals(2,limits.getJSONObject("MEMORY_LIMIT").getInt("reference"))
        assertEquals(1, limits.getJSONObject("MEMORY_LIMIT").getInt("invoked"))
        val skips = report.getJSONObject("archiveScheduleSkipsByRoute")
        assertEquals(1, skips.getInt("MEMORY_LIMIT/NO_OPTIONAL_CAPACITY"))
        assertEquals(1, skips.getInt("WARM_LIMIT/ONE_GROUP_LIMIT"))
        assertEquals(1, skips.getInt("MEMORY_LIMIT/CLOCK_UNAVAILABLE"))
        assertEquals(1,operations.getJSONObject("hud.draw").getJSONObject("SCREEN_RENDER_SAMPLE").getInt("consumed"))
    }

    @Test fun operationCaptureAloneSeesDistinctControlsAndInstallsInOneEpoch() {
        val coordinator = SelectionTransitionCoordinator<Any, Unit>()
        val router = PlaybackControlRouter(coordinator, { false }, { false }, { false }, {})
        assertFalse(DiagnosticLogs.recording)
        assertNull(PlanA31OwnerTrace.controlCapture)
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val result = try {
            coordinator.publishInstalled(Any())
            coordinator.publishInstalled(null)
            repeat(2) {
                router.dispatch(1, 0, 1, 0, { PlaybackControlEffectPolicy.Decision.APPLY }) {}
            }
            capture.finish()
        } finally { capture.finish() }
        assertEquals(0, result.getInt("findings"))
        for (op in listOf("selection.publish", "session.control")) {
            val platform = result.getJSONObject("operations").getJSONObject(op).getJSONObject("PLATFORM")
            assertEquals(2, platform.getInt("reference"))
            assertEquals(0, platform.getInt("consumed"))
        }
        val controls = checkNotNull(PlanA31OwnerTrace.beginControls())
        val together = checkNotNull(PlanA31OwnerTrace.beginOperations())
        try {
            repeat(2) {
                router.dispatch(1, 0, 1, 0, { PlaybackControlEffectPolicy.Decision.APPLY }) {}
            }
            assertEquals(2, controls.finish().getJSONObject("routes").getJSONObject("PLATFORM").getInt("completed"))
            val paired = together.finish()
            assertEquals(2, paired.getInt("recorded"))
            assertEquals(0, paired.getInt("findings"))
        } finally {
            controls.finish()
            together.finish()
        }
    }

    @Test fun permissionsDoNotCreditPlaybackAndClaimsNeedTheirReservation() {
        val coordinator = SelectionTransitionCoordinator<Any, Unit>()
        val missing = coordinator.reservePlaybackEffect(SelectionTransitionCoordinator.DelayedEffect.QUALITY)
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val report = try {
            assertTrue(coordinator.claimEffect(missing))
            val receipt = coordinator.reservePlaybackEffect(SelectionTransitionCoordinator.DelayedEffect.COMMENTARY)
            assertTrue(coordinator.claimEffect(receipt))
            assertFalse(coordinator.claimEffect(receipt))
            val token = coordinator.begin(null, Unit)
            assertTrue(coordinator.claimRestore(token, null))
            assertFalse(coordinator.claimRestore(token, null))
            capture.finish()
        } finally { capture.finish() }
        assertEquals(0, report.getInt("findings"))
        assertEquals(1, report.getInt("unmatchedPermissions"))
        val ops = report.getJSONObject("operations")
        assertFalse(ops.has("session.control"))
        assertEquals(2, ops.getJSONObject("session.claim").getJSONObject("PLATFORM_COMMENTARY").getInt("records"))
        assertEquals(0, ops.getJSONObject("selection.restore").getJSONObject("PLATFORM").getInt("consumed"))
    }

    @Test fun oneClickScreensOnlyConsumedCallerReceiptsFromTheCurrentRun() {
        val pairs = PlanA22CampaignMode.QUALIFICATION.pairs(41L)
        val owner = PlanA31OwnerTrace.Owner()
        owner.decision("selection.begin", 1, 1, true, true, true, false, "ORDINARY")
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val evidence = try {
            assertNull(PlanA31OwnerTrace.beginOperations())
            owner.decision("selection.begin", 2, 2, true, true, true, false, "OTHER")
            owner.decision("selection.accept", 2, 2, true, true, true, false, "OTHER")
            owner.decision("selection.begin", 4, 4, true, true, true, false, "ORDINARY")
            owner.decision("selection.accept", 5, 5, true, true, true, false, "ORDINARY")
            // The coordinator records an accepted but superseded decision as stale.
            owner.decision("selection.accept", 3, 3, true, true, false, false, "ORDINARY", "STALE")
            owner.decision("map.pose", 2, 2, true, true, true, false, "SCREEN_RENDER_SAMPLE")
            owner.decision("origin.admit", 1, 1, true, true, true, false, "PREPARATION")
            capture.finish()
        } finally { capture.finish() }
        owner.decision("tower.rank", 2, 3, true, true, true, false, "SCREEN_RENDER_SAMPLE")
        assertEquals(7, capture.finish().getInt("recorded"))
        val report = JSONObject().put("artifactIdentityVerified", true).put("networkRouteStable", true)
            .put("operationEvidence", evidence)
        fun status(index: Int): String = PlanA31Qualification.evaluate(report, pairs)
            .getJSONArray("checkpoints").getJSONObject(index).getString("status")
        assertEquals("UNVERIFIED", status(0))
        assertEquals("SCREENED", status(1))
        assertEquals("SCREENED", status(4))
        assertEquals("UNVERIFIED", status(5))
        assertEquals("UNVERIFIED", status(7))
        report.put("networkRouteStable", false)
        assertEquals("UNVERIFIED", status(1))
        assertEquals("UNVERIFIED", status(4))
    }

    @Test fun conflictingSelectionOutcomesInvalidateInAppReceiptEvidence() {
        val capture=PlanA31OwnerTrace.OperationCapture()
        for (op in listOf("begin","accept","cancel"))
            capture.record(1,"selection.$op",4,4,true,true,true,false,"ORDINARY","NONE")
        capture.record(1,"selection.begin",5,5,true,true,false,false,"ORDINARY","NONE")
        capture.record(1,"selection.cancel",6,6,true,true,false,false,"ORDINARY","STALE")
        capture.record(1,"selection.begin",7,7,false,false,false,true,"TV","PLATFORM_ROUTE")
        val row=capture.finish()
        assertEquals(2,row.getInt("findings"))
        assertEquals(0,row.getInt("unfinishedNativeSelections"))
        assertEquals(1,row.getJSONObject("fallbackAndUnusedByRoute").getInt("selection.cancel/ORDINARY/STALE"))
        assertEquals(1,row.getJSONObject("fallbackAndUnusedByRoute").getInt("selection.begin/TV/PLATFORM_ROUTE"))
    }

    @Test fun mediaRecoveryRequiresBodyProgressFromTheSameNativeGrant() {
        val report = JSONObject().put("artifactIdentityVerified", true).put("networkRouteStable", true)
        fun status(terminal: PlanA31OwnerTrace.Effect, matchingOwner: Boolean): String {
            val capture = PlanA31OwnerTrace.OperationCapture()
            capture.record(1, "origin.admit", 4, 1, true, true, true, false, "PROGRAMME", "NONE",
                PlanA31OwnerTrace.Effect.WAIT)
            capture.record(1, "origin.admit", 4, 1, true, true, true, false, "PROGRAMME", "NONE",
                PlanA31OwnerTrace.Effect.GRANTED)
            capture.record(if (matchingOwner) 1 else 2, "origin.admit", 4, 1, false, false, false, false,
                "PROGRAMME", "NONE", terminal)
            return PlanA31Qualification.evaluate(report.put("operationEvidence", capture.finish()), emptyList())
                .getJSONArray("checkpoints").getJSONObject(7).getString("status")
        }
        assertEquals("UNVERIFIED", status(PlanA31OwnerTrace.Effect.RESPONSE_ONLY, true))
        assertEquals("UNVERIFIED", status(PlanA31OwnerTrace.Effect.CANCELLED, true))
        assertEquals("UNVERIFIED", status(PlanA31OwnerTrace.Effect.BODY_PROGRESS, false))
        assertEquals("SCREENED", status(PlanA31OwnerTrace.Effect.BODY_PROGRESS, true))
    }

    @Test fun ordinaryReceiptsScreenOwnershipButDuplicateOrTruncatedReceiptsCannot() {
        val pairs = PlanA22CampaignMode.QUALIFICATION.pairs(41L)
        val campaign = JSONObject().put("artifactIdentityVerified", true).put("networkRouteStable", true)
        fun status(capture: PlanA31OwnerTrace.OperationCapture, index: Int) =
            PlanA31Qualification.evaluate(campaign.put("operationEvidence", capture.finish()), pairs)
                .getJSONArray("checkpoints").getJSONObject(index).getString("status")
        fun capture(limit: Int, conflicting: Boolean): PlanA31OwnerTrace.OperationCapture =
            PlanA31OwnerTrace.OperationCapture(limit).apply {
                record(1, "selection.begin", 4, 4, true, true, true, false, "ORDINARY", "NONE")
                record(1, "selection.accept", 4, 4, true, true, true, false, "ORDINARY", "NONE")
                if (conflicting)
                    record(1, "selection.accept", 4, 4, false, false, false, true, "OTHER", "PLATFORM_ROUTE")
            }
        val normal = capture(4, false)
        assertEquals("SCREENED", status(normal, 0))
        assertEquals("SCREENED", status(normal, 1))
        val conflicting = capture(4, true)
        assertEquals("FAILED", status(conflicting, 1))
        assertEquals("UNVERIFIED", status(conflicting, 0))
        campaign.put("result", "Focused follow-up complete")
        PlanA31Qualification.finalizeReport(campaign, pairs)
        assertEquals("PARTIAL: ownership receipts did not reconcile", campaign.getString("result"))
        assertEquals("Focused follow-up complete", campaign.getString("resultBeforeOperationReconciliation"))
        val truncated = capture(2, true)
        assertEquals(1, truncated.finish().getInt("discarded"))
        assertEquals("UNVERIFIED", status(truncated, 1))
    }

    @Test fun focusedCompletionRequiresAnIntactOwnershipCapture() {
        val campaign = JSONObject().put("artifactIdentityVerified", true).put("networkRouteStable", true)
            .put("focusedFollowUp", true).put("previouslyObservedContinuity", org.json.JSONArray(listOf(0, 1)))
            .put("adaptiveCanvasPreviouslyObserved", true).put("renditionPreviouslyObserved", true)
        val capture = PlanA31OwnerTrace.OperationCapture(1)
        capture.record(1, "map.pose", 0, 1, true, true, true, false, "SCREEN_RENDER_SAMPLE", "NONE")
        val complete = capture.finish()
        fun setEvidence(evidence: Any) = campaign.put("operationEvidence", evidence).put("result", "Focused follow-up complete")
        fun finalize() = PlanA31Qualification.finalizeReport(campaign, emptyList())
        fun verdict(key: String) = campaign.getJSONObject("qualification").getString(key)
        setEvidence(complete)
        finalize()
        assertEquals("FOCUSED_CASES_COMPLETE", verdict("screenResult"))
        for ((evidence, status, reason) in listOf(
            Triple(JSONObject(complete.toString()).put("discarded", 1), "TRUNCATED", "ownership capture discarded receipts"),
            Triple(PlanA31OwnerTrace.OperationCapture().apply { archive(Effect.ACTIVE) }.finish(),
                "UNMATCHED_ARCHIVE_CLAIMS", "archive claims lack a captured queue entry"),
            Triple(JSONObject(complete.toString()).put("unmatchedArchiveClaims", 2),
                "INVALID", "ownership receipt counters are invalid"),
            Triple(JSONObject(complete.toString()).put("recorded", 0), "EMPTY", "ownership receipts are missing"),
            Triple(JSONObject(complete.toString()).put("findings", true), "INVALID", "ownership receipt counters are invalid"),
            Triple(JSONObject.NULL, "NOT_RECORDED", "ownership receipts are missing"),
        )) {
            setEvidence(evidence)
            finalize()
            assertEquals("PARTIAL", verdict("screenResult"))
            assertEquals(status, verdict("operationReconciliationStatus"))
            assertEquals("PARTIAL: $reason", campaign.getString("result"))
            campaign.put("result", "CANCELLED")
            finalize()
            assertEquals("CANCELLED", campaign.getString("result"))
        }
    }

    @Test fun shortReportOnlyScreensCompletedOrdinaryEffectsWithIdentifiedScope() {
        val pairs = PlanA22CampaignMode.QUALIFICATION.pairs(41L)
        val ordinary = JSONObject().put("nativeCompleted",1).put("failed",0)
        val routes = JSONObject().put("CANDIDATE",JSONObject().put("nativeCompleted",2).put("failed",0))
        val evidence = JSONObject().put("scope","CONTROL_CALLBACKS_ONLY").put("routes",routes)
        val campaign = JSONObject().put("artifactIdentityVerified",true).put("networkRouteStable",true)
            .put("sessionControlEvidence",evidence)
        fun status() = PlanA31Qualification.evaluate(campaign,pairs)
            .getJSONArray("checkpoints").getJSONObject(6).getString("status")
        assertEquals("UNVERIFIED",status())
        routes.put("ORDINARY",ordinary)
        assertEquals("SCREENED",status())
        ordinary.put("failed",1)
        assertEquals("UNVERIFIED",status())
        ordinary.put("failed",0)
        campaign.put("artifactIdentityVerified",false)
        assertEquals("UNVERIFIED",status())
    }

    @Test fun shortCampaignRetainsAnIndependentCheckpointAndPreservesFullInventory() {
        val mode = PlanA22CampaignMode.QUALIFICATION
        val pairs = mode.pairs(41L)
        assertTrue(pairs.isNotEmpty())
        assertEquals(15, PlanA22CampaignMode.COMPLETE.pairs(41L).size)
        assertEquals(6, PlanA22CampaignMode.COMPLETE.timelineOrder().size)
        val qualification = PlanA31Qualification.evaluate(JSONObject(), pairs)
        assertEquals(12, qualification.getInt("activeCount"))
        val checkpoints = qualification.getJSONArray("checkpoints")
        assertEquals(13, checkpoints.length())
        assertEquals("ON_HOLD", checkpoints.getJSONObject(8).getString("status"))
        assertEquals("PARTIAL", qualification.getString("screenResult"))
        val short = JSONObject().put("run", 41L).put("campaignMode", mode.name).put("qualification", qualification)
        val full = JSONObject().put("run", 42L).put("campaignMode", "COMPLETE")
        PlanA22Zip.checkpoint(app, full)
        PlanA22Zip.checkpoint(app, short)
        assertEquals(41L, PlanA22Zip.readLast(app, short = true)?.getLong("run"))
        assertEquals(42L, PlanA22Zip.readLast(app)?.getLong("run"))
        assertEquals(41L, (PlanA22Zip.readForResume(app, short = true) as PlanA22Zip.ResumeCheckpoint.Saved)
            .report.getLong("run"))
    }

    @Test fun returningWhileTheComparisonOwnsItsFilesCannotFinalizeOrDeleteThem() = kotlinx.coroutines.runBlocking {
        val token=java.util.UUID.randomUUID().toString()
        val sample=File(app.cacheDir,"a23-$token.fmp4").apply { writeBytes(byteArrayOf(3,1)) }
        val report=File(app.filesDir,"a23-last.json")
        val row=JSONObject().put("token",token).put("workerJournalLease",true)
            .put("result","IN_PROGRESS").put("lastStage","Synchronized A/V seek arm 2/4")
        report.writeText(row.toString())
        PlanA23ReplayProbeReturn.remember(app,token)
        checkNotNull(ReplayWorkerLease.acquire(app.filesDir)).use {
            PlanA23ReplayProbeReturn.notifyIfPending(app)
            assertTrue(sample.isFile)
            assertEquals("IN_PROGRESS",JSONObject(report.readText()).getString("result"))
        }
        // No exit reason is invented when Android supplies none.
        PlanA23ReplayProbeReturn.notifyIfPending(app)
        val saved=JSONObject(report.readText())
        assertEquals("INCOMPLETE",saved.getString("result"))
        assertEquals("WORKER_RETURN_UNCONFIRMED",saved.getString("reason"))
        assertEquals(row.getString("lastStage"),saved.getString("lastStage"))
        assertFalse(sample.exists())
    }

    @Test fun recoverOnlyNewWholeEventsForTheInterruptedToken() {
        val events=File(app.filesDir,"interrupted-events.log")
        fun read(at:Long)=PlanA23ReplayProbeReturn.recoverStage(events,at)
        events.writeText("998 Decode arm 1/4 Rust NDK\nnative elapsedMs=10 NATIVE_DONE\n1005 Retiring output\n1010 Partial")
        assertEquals("Retiring output",read(1000))
        assertNull(read(-1))
        assertNull(read(1005))
        events.appendText("\n1 Reordered\n")
        assertNull(read(1))
        events.writeText("1005 Partial")
        assertNull(read(1000))
    }

    @Test fun recoverStalledWorkerBetweenTwoCheckpointsAndKeepThePreviousArm() = kotlinx.coroutines.runBlocking {
        val token=java.util.UUID.randomUUID().toString()
        val report=File(app.filesDir,"a23-last.json")
        val events=File(app.filesDir,"a23-$token-events.log")
        val row=JSONObject().put("token",token).put("workerJournalLease",true)
            .put("result","IN_PROGRESS").put("lastStage","Decode arm 3/4 Rust NDK")
            .put("checkpointElapsedMs",470).put("arms",org.json.JSONArray().put("previous"))
        report.writeText(row.toString())
        events.writeText("400 Decode arm 3/4 Rust NDK\nnative elapsedMs=25 OUTPUT\n500 Decode arm 4/4 Media3\n")
        PlanA23ReplayProbeReturn.remember(app,token)
        PlanA23ReplayProbeReturn.notifyIfPending(app)
        val recovered=JSONObject(report.readText())
        assertEquals("INCOMPLETE",recovered.getString("result"))
        assertEquals("Decode arm 3/4 Rust NDK",recovered.getString("lastCommittedStage"))
        assertEquals("Decode arm 4/4 Media3",recovered.getString("lastStage"))
        assertEquals("previous",recovered.getJSONArray("arms").getString(0))
    }

    @Test fun checkpointWorkerPublishesBlockedReasonAndToastsOnMain() {
        val reason="No saved benchmark " + java.util.UUID.randomUUID()
        val attempt=PlanA22Launch.Attempt(app,PlanA22Launch.Action.REMAINING)
        val caller=java.util.concurrent.FutureTask {
            check(android.os.Looper.myLooper()==null)
            PlanA22Launch.record(attempt,PlanA22Launch.Phase.BLOCKED,reason)
            val deadline=System.nanoTime()+5_000_000_000L
            while(PlanA22Zip.lastLaunchMessage(app)!=reason && System.nanoTime()<deadline) Thread.sleep(10)
            PlanA22Zip.lastLaunchMessage(app)
        }
        Thread(caller,"checkpoint-completion").start()
        org.junit.Assert.assertEquals(reason,caller.get(7,java.util.concurrent.TimeUnit.SECONDS))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        org.junit.Assert.assertEquals(reason,org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test fun interruptedAdmissionCannotLookLikeAnActiveCampaignAfterRestart() {
        val event=JSONObject().put("reason","Starting the benchmark…")
        for (phase in listOf("CHECKING","STARTING","RUNNING")) {
            PlanA22Zip.recordLaunch(app,event.put("phase",phase).put("processSession","previous"))
            assertTrue(PlanA22Zip.lastLaunchMessage(app)!!.contains("interrupted"))
        }
        PlanA22Zip.recordLaunch(app,event.put("processSession",PlanA22Launch.processSession))
        assertEquals("Starting the benchmark…",PlanA22Zip.lastLaunchMessage(app))
        PlanA22Zip.recordLaunch(app,event.put("phase","BLOCKED").put("reason","Storage full")
            .put("processSession","previous"))
        assertEquals("Storage full",PlanA22Zip.lastLaunchMessage(app))
    }

    @Test fun phoneRestartAndPublication() = exercisePolicy()

    @org.robolectric.annotation.Config(qualifiers = "w960dp-h540dp-land-television")
    @Test fun televisionRestartAndPublication() = exercisePolicy()

    private fun exercisePolicy() {
        val store = downloads()
        val settings = Settings(app)
        val saved = settings.thermalPlaybackAdaptation
        val samples = org.json.JSONArray()
        val main = shadowOf(android.os.Looper.getMainLooper())
        try {
            for (enabled in listOf(false, true, false)) {
                settings.updateThermalPlaybackAdaptation(!enabled)
                val stale = VideoThermalBudget.policy
                val worker = ReplayPolicy()
                // A transition between launch and worker registration loses its broadcast.
                settings.updateThermalPlaybackAdaptation(enabled)
                main.idle()
                androidx.core.content.ContextCompat.registerReceiver(app, worker,
                    android.content.IntentFilter(VideoThermalBudget.POLICY_CHANGED),
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
                try {
                    assertFalse(worker.awaitReady(0))
                    worker.request(app)
                    main.idle()
                    assertTrue(worker.awaitReady(0))
                    worker.onReceive(app,android.content.Intent(VideoThermalBudget.POLICY_CHANGED)
                        .putExtra("thermalPlaybackAdaptation",stale.enabled)
                        .putExtra("thermalPolicyGenerationNs",stale.generationNs))
                    assertEquals(enabled,worker.snapshot.enabled)
                    assertEquals(VideoThermalBudget.policy, worker.snapshot)
                    for (next in listOf(!enabled,enabled)) {
                        settings.updateThermalPlaybackAdaptation(next)
                        main.idle()
                        assertEquals(next,worker.snapshot.enabled)
                        assertEquals(VideoThermalBudget.policy,worker.snapshot)
                    }
                } finally { app.unregisterReceiver(worker) }
                // Same cold preference read used by the local Cast receiver.
                VideoThermalBudget.setAdaptation(!enabled)
                VideoThermalBudget.loadPreference(app)
                assertEquals(enabled, VideoThermalBudget.adaptationEnabled)
                assertEquals(enabled, Settings(app).thermalPlaybackAdaptation)
                for (raw in -1..6) {
                    assertEquals(if (enabled) raw else 0, VideoThermalBudget.effectiveStatus(raw))
                    samples.put(PlanRProductionBenchmark.DeviceSample(10,1,1,1,1,1,300,raw,JSONObject()).json())
                }
                val report = summary(42).put("samples",samples)
                PlanA22Zip.checkpoint(app,report)
                assertEquals(samples.toString(),PlanA22Zip.readLast(app)!!.getJSONArray("samples").toString())
            }
            assertTrue(PlanA22Zip.exportLast(app))
            ZipFile(store.visible.values.single()).use { zip ->
                val rows = JSONObject(zip.getInputStream(zip.getEntry("summary.json")).bufferedReader()
                    .use { it.readText() }).getJSONArray("samples")
                assertEquals(24,rows.length())
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    assertEquals(i % 8 - 1, row.getInt("thermalStatus"))
                    assertEquals(i in 8..15, row.getBoolean("thermalPlaybackAdaptation"))
                    if (i == 8 || i == 16) assertTrue(row.getLong("thermalPolicyGenerationNs") >
                        rows.getJSONObject(i-1).getLong("thermalPolicyGenerationNs"))
                }
            }
        } finally { settings.updateThermalPlaybackAdaptation(saved) }
    }

    private enum class Fault { NONE, PERMISSION, FULL, CORRUPT, UPDATE, RECEIPT }
    private class Downloads(val app:Context):ContentProvider() {
        var fault=Fault.NONE
        val visible=linkedMapOf<String,File>()
        private val pending=linkedMapOf<Uri,File>()
        val uncommitted get()=pending.size
        var deleted=0
        override fun onCreate()=true
        override fun getType(uri:Uri):String?=null
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,
                           args:Array<out String>?,sort:String?):Cursor?=null
        override fun insert(uri:Uri,values:ContentValues?):Uri {
            if(fault==Fault.PERMISSION) throw SecurityException("Downloads denied")
            checkNotNull(values)
            check(values.getAsInteger(MediaStore.MediaColumns.IS_PENDING)==1)
            val name=values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            if(fault==Fault.RECEIPT && name.endsWith(".json")) throw SecurityException("No receipt")
            val id=Uri.withAppendedPath(uri,name)
            val file=File(app.cacheDir,name)
            pending[id]=file
            val store=shadowOf(app.contentResolver)
            store.registerOutputStreamSupplier(id) {
                if (fault==Fault.FULL) throw FileNotFoundException("No space left on device")
                file.outputStream()
            }
            store.registerInputStreamSupplier(id) {
                if(fault==Fault.CORRUPT) file.appendBytes(byteArrayOf(7))
                file.inputStream()
            }
            return id
        }
        override fun update(uri:Uri,values:ContentValues?,selection:String?,args:Array<out String>?):Int {
            if(fault==Fault.UPDATE) return 0
            check(values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING)==0)
            val file=checkNotNull(pending.remove(uri))
            visible[file.name]=file
            return 1
        }
        override fun delete(uri:Uri,selection:String?,args:Array<out String>?):Int {
            deleted++
            pending.remove(uri)?.delete()
            return 1
        }
    }

    private fun downloads():Downloads {
        val provider=Downloads(app)
        val authority=checkNotNull(MediaStore.Downloads.EXTERNAL_CONTENT_URI.authority)
        provider.attachInfo(app, ProviderInfo().also { it.authority=authority })
        ShadowContentResolver.registerProviderInternal(authority,provider)
        return provider
    }

    private fun summary(run:Long)=JSONObject().put("sourceSha","a".repeat(40)).put("apkSha256","d".repeat(64))
        .put("run",run).put("result","COMPLETE_SCREEN_ONLY")
        .put("cells",org.json.JSONArray().put(JSONObject().put("result","OBSERVED").put("serial",run)))

    @Test fun returnIsBoundToCurrentScreenAndRun() {
        val owner=Any()
        val ticket=CatalogueReturn(20L,owner)
        assertFalse(ticket.acknowledge(Any(),true,true,30L))
        assertFalse(ticket.acknowledge(owner,false,true,30L))
        assertFalse(ticket.acknowledge(owner,true,false,30L))
        assertFalse(ticket.acknowledge(owner,true,true,19L))
        assertTrue(ticket.acknowledge(owner,true,true,30L))
        assertFalse(ticket.acknowledge(owner,true,true,31L))
        assertEquals(10L,kotlinx.coroutines.runBlocking { ticket.awaitMs() })
        val retired=CatalogueReturn(20L,owner)
        retired.retire()
        assertFalse(retired.acknowledge(owner,true,true,32L))
    }

    @Test fun stalledTerminalStorageReturnsAndPreventsOverlappingPublication() = kotlinx.coroutines.runBlocking<Unit> {
        val entered=java.util.concurrent.CountDownLatch(1)
        val allowReturn=java.util.concurrent.CountDownLatch(1)
        try {
            val result=PlanA22Zip.awaitTerminalIo(500L) {
                entered.countDown()
                check(allowReturn.await(5,java.util.concurrent.TimeUnit.SECONDS))
                true
            }
            assertNull(result)
            assertEquals(0L,entered.count)
            assertTrue(PlanA22Zip.terminalWorkerBusy)
            assertNull(PlanA22Zip.awaitTerminalIo(100L) { fail("Overlapping publication"); true })
        } finally {
            allowReturn.countDown()
            kotlinx.coroutines.withTimeout(2_000L) {
                while (PlanA22Zip.terminalWorkerBusy) kotlinx.coroutines.delay(10L)
            }
        }
        assertEquals(true,PlanA22Zip.awaitTerminalIo(2_000L) { true })
    }

    @Test fun interruptedCampaignRecoversLatestActionWithoutCreditingItsCompletion() {
        SystemClock.sleep(5)
        val run = SystemClock.elapsedRealtime()
        val campaign = summary(run).put("result","IN_PROGRESS").put("stageSession","current")
            .put("lastStage","CHECKPOINT").put("actions",org.json.JSONArray().put(JSONObject().put("result","READY")))
        PlanA22Zip.checkpoint(app,campaign)
        fun last() = checkNotNull(PlanA22Zip.readLast(app))

        assertTrue(PlanA22Zip.recordStage(app,run,"earlier","WRONG_SESSION",1))
        assertEquals("CHECKPOINT",last().getString("lastStage"))
        assertTrue(PlanA22Zip.recordStage(app,run,"current","OLDER_ACTION",0))
        assertFalse(last().has("interruptedStage"))

        SystemClock.sleep(5)
        assertTrue(PlanA22Zip.recordStage(app,run,"current","ADD_CAMERAS",1))
        val interrupted = last()
        assertEquals("ADD_CAMERAS",interrupted.getString("lastStage"))
        assertEquals("START_RECORDED_COMPLETION_UNKNOWN",interrupted.getJSONObject("interruptedStage").getString("scope"))
        assertEquals("IN_PROGRESS",interrupted.getString("result"))
        assertEquals(1,interrupted.getJSONArray("actions").length())

        SystemClock.sleep(5)
        PlanA22Zip.checkpoint(app,campaign.put("lastStage","NEW_CHECKPOINT"))
        assertFalse(last().has("interruptedStage"))
        assertEquals("NEW_CHECKPOINT",last().getString("lastStage"))
        assertFalse(PlanA22Zip.recordStage(app,run,"current","x".repeat(201),2))
    }

    @Test fun missingOrStaleTerminalActionsCannotCompleteAnExportedCampaign() {
        val files=downloads()
        fun finish(frame:Boolean):JSONObject {
            SystemClock.sleep(5)
            val run=SystemClock.elapsedRealtime()
            val report=summary(run).put("terminalProtocol",1).put("terminalViewerSelectionCleared",true)
                .put("cleanupStartedMs",0).put("cleanupFinishedMs",0)
                .put("catalogueFrameMs",if (frame) 0 else JSONObject.NULL)
            return PlanA22Zip.finish(app,run,1000L,report)
        }
        fun last()=PlanA22Zip.readLast(app)!!.getJSONObject("terminalArchiveReceipt")
        val old=finish(true)
        assertTrue(last().getString("result").contains("interrupted"))
        val current=finish(true)
        assertFalse(PlanA22Zip.complete(app,old,true,100L))
        val stale=JSONObject(current.toString()).put("terminalAttempt",old.getString("terminalAttempt"))
        assertFalse(PlanA22Zip.complete(app,stale,true,100L))
        assertTrue(PlanA22Zip.complete(app,current,true,100L))
        val published=JSONObject(files.visible.getValue("GrandVisor-A22-${current.getLong("run")}-completion.json").readText())
        assertEquals("FINISHED",published.getString("terminalPhase"))
        assertTrue(published.getBoolean("notificationDispatched"))
        assertEquals(current.getString("terminalAttempt"),published.getString("terminalAttempt"))
        assertFalse(PlanA22Zip.complete(app,current,true,100L))
        assertEquals("COMPLETE_SCREEN_ONLY",last().getString("result"))
        assertTrue(last().getBoolean("terminalWithinBudget"))
        assertTrue(PlanA22Zip.complete(app,finish(false),true,100L))
        assertTrue(last().getString("result").contains("catalogue"))
        assertTrue(PlanA22Zip.complete(app,finish(true),false,100L))
        assertTrue(last().getString("result").contains("notification failed"))
        assertTrue(PlanA22Zip.complete(app,finish(true),true,1001L))
        assertFalse(last().getBoolean("terminalWithinBudget"))
        assertTrue(last().getString("result").contains("exceeded"))
    }

    @Test fun failuresKeepPrivateResultsAndNeverPublishBadBytes() {
        val store=downloads()
        val faults=listOf(Fault.PERMISSION,Fault.FULL,Fault.CORRUPT,Fault.UPDATE)
        for ((index,fault) in faults.withIndex()) {
            val run=100L+index
            store.fault=fault
            val terminal=PlanA22Zip.finish(app,run,1_200_000,summary(run))
            assertTrue(terminal.getBoolean("checkpointSaved"))
            assertTrue(terminal.getBoolean("terminalReceiptSaved"))
            assertFalse(terminal.getBoolean("zipPublished"))
            assertFalse(terminal.getBoolean("archiveReadbackVerified"))
            assertEquals(0,store.uncommitted)
            assertTrue(store.visible.isEmpty())
            assertEquals(run,PlanA22Zip.readLast(app)!!.getJSONArray("cells").getJSONObject(0).getLong("serial"))
        }
        assertEquals(3,store.deleted)
        store.fault=Fault.NONE
        assertTrue(PlanA22Zip.exportLast(app))
        ZipFile(store.visible.values.single()).use { zip ->
            val saved=JSONObject(zip.getInputStream(zip.getEntry("summary.json")).bufferedReader().use { it.readText() })
            assertEquals(103L,saved.getLong("run"))
            // A later manual export cannot rewrite the original timing failure.
            assertFalse(saved.getJSONObject("terminalArchiveReceipt").getBoolean("zipPublished"))
        }
    }

    @Test fun zipAndTimingReceiptHaveIndependentPublicationOutcomes() {
        val store=downloads()
        store.fault=Fault.RECEIPT
        val now=SystemClock.elapsedRealtime()
        val receipt=PlanA22Zip.finish(app,now,1_200_000,summary(now))
        assertTrue(receipt.getBoolean("zipPublished"))
        assertFalse(receipt.getBoolean("publicReceiptSaved"))
        assertTrue(receipt.getString("result").startsWith("PARTIAL"))
        assertEquals(1,store.visible.size)
        store.fault=Fault.NONE
        val run=now+1
        PlanA22Zip.checkpoint(app,summary(run))
        assertFalse(PlanA22Zip.readLast(app)!!.has("terminalArchiveReceipt"))
        SystemClock.sleep(30L)
        val late=PlanA22Zip.finish(app,run,10L,summary(run))
        assertTrue(late.getBoolean("publicReceiptSaved"))
        assertFalse(late.getBoolean("withinBudget"))
        assertEquals(3,store.visible.size)
        val public=JSONObject(store.visible.values.single { it.extension=="json" }.readText())
        assertEquals(run,public.getLong("run"))
        assertFalse(public.getBoolean("withinBudget"))
        val archive=store.visible.getValue("GrandVisor-A22-$run.zip")
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
        assertEquals(digest.joinToString("") { "%02x".format(it.toInt() and 255) },public.getString("archiveSha256"))
        PlanA22Zip.checkpoint(app,summary(run).put("apkSha256","c".repeat(64)))
        assertFalse(PlanA22Zip.readLast(app)!!.has("terminalArchiveReceipt"))
    }

    @Test fun comparisonExportIsBoundToTerminalWorkerAndChecksReadback() {
        val store=downloads()
        val token="e".repeat(36)
        val file=File(app.filesDir,"a23-last.json")
        val report=summary(12L).put("token",token)
        file.writeText(report.put("result","IN_PROGRESS").toString())
        assertThrows(IllegalStateException::class.java) { BenchmarkPublication.exportReplay(app,token) }
        file.writeText(report.put("result","INCOMPLETE").put("reason","WORKER_LOW_MEMORY").toString())
        assertThrows(IllegalStateException::class.java) { BenchmarkPublication.exportReplay(app,"b".repeat(36)) }
        File(app.filesDir,"a23-$token-events.log").writeText("last event")
        store.fault=Fault.CORRUPT
        assertThrows(IllegalStateException::class.java) { BenchmarkPublication.exportReplay(app,token) }
        assertEquals(0,store.uncommitted)
        assertEquals(1,store.deleted)
        assertTrue(store.visible.isEmpty())
        store.fault=Fault.NONE
        val saved=BenchmarkPublication.exportReplay(app,token)
        ZipFile(store.visible.getValue(saved)).use { zip ->
            val summary=JSONObject(zip.getInputStream(zip.getEntry("summary.json")).bufferedReader().use { it.readText() })
            assertEquals("WORKER_LOW_MEMORY",summary.getString("reason"))
            assertEquals("last event",zip.getInputStream(zip.getEntry("events.log")).bufferedReader().use { it.readText() })
        }
    }

    @Test fun firstPublicationBindsPrivateAndPublicReceiptsToIdenticalBytes() {
        val store=downloads()
        val run=SystemClock.elapsedRealtime()
        val receipt=PlanA22Zip.finish(app,run,1_200_000L,summary(run))
        for (field in listOf("terminalReceiptSaved","zipPublished","archiveReadbackVerified",
            "withinBudget","checkpointSaved","publicReceiptSaved")) assertTrue(field,receipt.getBoolean(field))
        val privateReceipt=PlanA22Zip.readLast(app)!!.getJSONObject("terminalArchiveReceipt")
        val public=JSONObject(store.visible.values.single { it.extension=="json" }.readText())
        for (key in listOf("archiveSha256","apkSha256","sourceSha","run","elapsedThroughZipPublicationMs")) {
            assertEquals(receipt.get(key).toString(),privateReceipt.get(key).toString())
            assertEquals(receipt.get(key).toString(),public.get(key).toString())
        }
        assertEquals(2,store.visible.size)
    }

    @Test fun noPrivateStorageNeverCountsAsComplete() {
        downloads()
        val inaccessible=File(app.cacheDir,"regular-file").also { it.writeText("not a directory") }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=inaccessible }
        val run=SystemClock.elapsedRealtime()
        val receipt=PlanA22Zip.finish(context,run,1_200_000,summary(run))
        assertFalse(receipt.getBoolean("checkpointSaved"))
        assertFalse(receipt.getBoolean("terminalReceiptSaved"))
        assertTrue(receipt.getString("result").startsWith("PARTIAL"))
        assertNull(PlanA22Zip.readLast(context))
    }
}
