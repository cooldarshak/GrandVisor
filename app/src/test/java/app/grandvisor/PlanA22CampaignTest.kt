package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA22CampaignTest {
    @Test fun providerBlockedPairStaysOpenWithoutRecommendingAnIdenticalRun() {
        val report = org.json.JSONObject()
        val pair = "A3_METADATA_PAYLOAD_4"
        val row = org.json.JSONObject().put("pair",pair).put("status","UNVERIFIED_OR_INCOMPLETE")
            .put("networkRouteStable",true).put("artifactIdentityVerified",true)
            .put("qualificationReason","PROVIDER_DID_NOT_OFFER_FRESH_CACHEABLE_METADATA")
        val rows = org.json.JSONArray().put(row)
        assertTrue(PlanA31Continuity.recordRetryAdvice(report,rows))
        assertEquals(0,report.getJSONArray("rerunRecommendedPairs").length())
        assertEquals(pair,report.getJSONArray("requiresCacheableResponsePairs").getString(0))
        assertEquals("UNVERIFIED_OR_INCOMPLETE",row.getString("status"))
        row.put("qualificationReason","PROVIDER_METADATA_FINAL_URI_UNVERIFIED")
        assertFalse(PlanA31Continuity.recordRetryAdvice(report,rows))
        assertEquals(pair,report.getJSONArray("rerunRecommendedPairs").getString(0))
    }

    @Test fun rapidSeekAcceptsSameHostOnlyAfterFreshExactDispatchAndTwoAdvancingFrames() {
        val target = 2_438_546L
        for (protection in listOf("CLEAR", "DRM")) {
            val evidence = PlanA22RapidSeekEvidence(target,protection)
            val source = app.grandvisor.scene.SelectionSwapEvidence.Target(61L,mapOf(1 to 0,2 to 1))
            val first = PlanA22RapidSeekEvidence.Frame(Any(),12L,source,protection,3L,target,112L,
                410,target+120,150L)
            val second = first.copy(count=414, positionMs=target+220, elapsedMs=250L)
            evidence.recordAdmission(admitted = true, prepared = true, seekIssued = true)
            evidence.recordDispatch(1L,target)
            assertFalse(evidence.observeFrame(first.copy(firstCodecElapsedMs = -1)))
            assertFalse(evidence.observeFrame(first.copy(firstCodecPositionMs = target - 5_000)))
            assertFalse(evidence.observeFrame(first))
            assertFalse(evidence.observeFrame(first.copy(elapsedMs=180L)))
            assertTrue(evidence.observeFrame(second))
            assertTrue(PlanA22Resume.rapidVerified(evidence.report,protection))
            evidence.recordDispatch(2L,target)
            assertFalse(evidence.observeFrame(second))
            assertFalse(PlanA22Resume.rapidVerified(evidence.report,protection))
            evidence.recordDispatch(1L,target + 1)
            assertFalse(evidence.observeFrame(second))
            evidence.recordDispatch(1L,target)
            assertFalse(evidence.observeFrame(first))
            assertFalse(evidence.observeFrame(second.copy(source = source.copy(revision=62L))))
            assertFalse(evidence.observeFrame(second.copy(owner = Any())))
            assertFalse(evidence.observeFrame(second.copy(protection = "UNKNOWN")))
        }
    }

    @Test fun focusedCoverageShowsOnlyScheduledWorkAndCountsHistoricalPairIdsOnce() {
        val report = org.json.JSONObject().put("focusedFollowUp",true)
            .put("historicalPairIds",org.json.JSONArray(listOf("pair-1","pair-2")))
            .put("focusedBaseline",org.json.JSONObject()
                .put("pairIds",org.json.JSONArray(listOf("pair-2","pair-3"))))
        val coverage = PlanA22CampaignMode.QUALIFICATION.coverage(report,org.json.JSONArray())
        assertEquals(0,coverage.getInt("mapPositionsPlanned"))
        assertEquals(0,coverage.getInt("hudWindowsPlanned"))
        assertEquals(2,coverage.getInt("continuityPlanned"))
        assertEquals(3,coverage.getInt("historicalPairs"))
    }

    @Test fun enduranceNeedsRealMediaAndFrameProgressAtTheRequestedSpeed() {
        assertFalse(PlanA22Endurance.fits(1_500_000,1.5f))
        assertTrue(PlanA22Endurance.fits(1_900_000,1.5f))
        val rows=org.json.JSONArray()
        repeat(121) { i ->
            rows.put(org.json.JSONObject().put("elapsedMs",100+i*10000).put("positionMs",300+i*15000)
                .put("localRenderedBuffers",300+i*500).put("playbackReady",true))
        }
        assertTrue(PlanA22Endurance.observed(rows,1.5f))
        assertFalse(PlanA22Endurance.observed(rows,1f))
        val sample=rows.getJSONObject(50)
        for (key in listOf("positionMs","localRenderedBuffers","playbackReady","elapsedMs")) {
            val original=sample.get(key)
            sample.put(key,if(key=="playbackReady")false else rows.getJSONObject(49).get(key))
            assertFalse(PlanA22Endurance.observed(rows,1.5f))
            sample.put(key,original)
        }
        rows.remove(120)
        assertFalse(PlanA22Endurance.observed(rows,1.5f))
    }

    @Test fun completeHasAllRequestedUniquePairs() {
        assertEquals(20*60_000L,PlanA22CampaignMode.COMPLETE.budgetMs)
        val pairs=PlanA22CampaignMode.COMPLETE.pairs(123)
        assertEquals(15,pairs.size)
        assertEquals(PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE,pairs.first().factor)
        assertEquals(15,pairs.map{it.id}.distinct().size)
        assertTrue(pairs.any{it.factor==PlanA2AutomaticSchedule.Factor.SCHEDULER_SHADOW&&it.count==8})
        assertTrue(pairs.any{it.factor==PlanA2AutomaticSchedule.Factor.MAP_POSE&&it.count==1})
    }
    @Test fun sequenceIncludesOriginalContinuityAndFiveToOne() {
        val counts=PlanA22CampaignMode.selectionCounts
        assertEquals(listOf(4,2,4,8,4,1),counts.take(6))
        assertTrue(counts.zipWithNext().contains(5 to 1))
    }
    @Test fun timelinePairsBalanceOrder() {
        assertEquals(listOf(false,true,true,false,false,true),PlanA22CampaignMode.COMPLETE.timelineOrder())
    }

    @Test fun adaptiveCanvasProofIncludesFullRemovalAndExactRestoration() {
        assertEquals(listOf(2,1,2),PlanA22CampaignMode.adaptiveProofCounts(2))
        assertEquals(listOf(2,1,2,3,4,3,4,1,4),PlanA22CampaignMode.adaptiveProofCounts(4))
        assertEquals(listOf(2,1,2,3,4,3,4,8,1,8),PlanA22CampaignMode.adaptiveProofCounts(8))
        assertTrue(PlanA22CampaignMode.adaptiveProofCounts(1).isEmpty())
    }
    @Test fun skippedArmsAreExcludedFromStartedAndMeasuredCounts() {
        val rows = org.json.JSONArray()
            .put(org.json.JSONObject().put("started", true).put("cpuObservationMs", 12000))
            .put(org.json.JSONObject().put("started", true).put("result", "FAILED_DIAGNOSTIC_ACTION"))
            .put(org.json.JSONObject().put("result", "NOT_RUN_BUDGET"))
        val report = org.json.JSONObject().put("continuity", org.json.JSONArray()
            .put(org.json.JSONObject().put("result", "OBSERVED_INTERNAL_ONLY")))
        val coverage = PlanA22CampaignMode.COMPLETE.coverage(report, rows)
        assertEquals(2, coverage.getInt("startedArms"))
        assertEquals(1, coverage.getInt("measuredArms"))
        assertEquals(1, coverage.getInt("budgetSkippedArms"))
        assertEquals(1, coverage.getInt("continuityObserved"))
        assertEquals(6, coverage.getInt("continuityPlanned"))
        assertEquals(6, coverage.getInt("hudWindowsPlanned"))
        assertEquals(0, coverage.getInt("hudWindowsObserved"))
    }

    @Test fun extendedRepeatsAreUniqueAndBalanced() {
        val pairs=PlanA22CampaignMode.EXTENDED.pairs(123)
        assertEquals(45,pairs.size)
        assertEquals(45,pairs.map{it.id}.distinct().size)
        assertEquals(!pairs[0].comparisonFirst,pairs[15].comparisonFirst)
        assertEquals(pairs[0].comparisonFirst,pairs[30].comparisonFirst)
    }
    @Test fun finalizesInflightAndUnstartedPhasesAtDeadline() {
        val active = org.json.JSONObject().put("index", 0).put("actionStart", 4)
        val report = org.json.JSONObject().put("continuity", org.json.JSONArray().put(active))
        PlanA25CampaignDisposition.finalizePhases(
            report, listOf(false, true), listOf("AA_FIRST"), 8, PlanA25CampaignDisposition.BUDGET
        )
        assertEquals("INTERRUPTED_BUDGET", active.getString("result"))
        assertEquals(8, active.getInt("actionEnd"))
        assertEquals("NOT_RUN_BUDGET", report.getJSONArray("continuity").getJSONObject(1).getString("result"))
        assertEquals("NOT_RUN_BUDGET", report.getJSONArray("baselineWindows").getJSONObject(0).getString("result"))
        assertEquals("NOT_RUN_BUDGET", report.getJSONObject("exactRenditionTransition").getString("result"))
    }

    @Test fun terminalReceiptDistinguishesMeasurementFromExportOutcome() {
        val savedInTime = PlanA22Zip.terminalReceipt(1000, 1200000, 1199999, true, "COMPLETE")
        val savedLate = PlanA22Zip.terminalReceipt(1000, 1200000, 1200001, true, "COMPLETE")
        val failed = PlanA22Zip.terminalReceipt(1000, 1200000, 1000, false, "COMPLETE")
        assertEquals("COMPLETE", savedInTime.getString("result"))
        assertEquals("COMPLETE", savedLate.getString("measurementResult"))
        assertFalse(savedLate.getBoolean("withinBudget"))
        assertTrue(savedLate.getBoolean("zipPublished"))
        assertEquals("PARTIAL: end-to-end benchmark exceeded budget", savedLate.getString("result"))
        assertEquals("PARTIAL: benchmark ZIP export failed", failed.getString("result"))
    }

    @Test fun interruptedGeometryKeepsAlreadyObservedPositions() {
        val positions = org.json.JSONArray().put(org.json.JSONObject().put("result", "GEOMETRY_PASS"))
        val geometry = org.json.JSONObject().put("result", "IN_PROGRESS").put("positions", positions)
        val rendition = org.json.JSONObject().put("result", "IN_PROGRESS")
        val report = org.json.JSONObject().put("mapGeometry", geometry).put("exactRenditionTransition", rendition)
        PlanA25CampaignDisposition.finalizePhases(report, emptyList(), emptyList(), 0, PlanA25CampaignDisposition.BUDGET)
        assertEquals(PlanA25CampaignDisposition.INTERRUPTED_BUDGET, geometry.getString("result"))
        val coverage = PlanA22CampaignMode.COMPLETE.coverage(report, org.json.JSONArray())
        assertEquals(1, coverage.getInt("mapPositionsObserved"))
        assertEquals(PlanA25CampaignDisposition.INTERRUPTED_BUDGET, coverage.getString("exactRenditionTransition"))
    }
}
