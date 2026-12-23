package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanRProductionProfileTest {
    @Test fun productionPickerRejectsUnrelatedAndReplacedTrials() {
        PlanRProduction.reset()
        try {
            assertTrue(PlanRProduction.allowsPreparedPicker(null))
            val comparison = PlanRProduction.select(PlanRProductionProfile.STANDARD)
            assertFalse(PlanRProduction.allowsPreparedPicker(null))
            assertFalse(PlanRProduction.allowsPreparedPicker(comparison))
            val camera = PlanRProduction.select(PlanRProductionProfile.STANDARD, productionPicker = true)
            assertTrue(PlanRProduction.allowsPreparedPicker(camera))
            assertFalse(PlanRProduction.allowsPreparedPicker(comparison))
            val progressive = PlanRProduction.select(PlanRProductionProfile.PROGRESSIVE_NATIVE, productionPicker = true)
            assertFalse(PlanRProduction.allowsPreparedPicker(camera))
            assertFalse(PlanRProduction.allowsPreparedPicker(progressive))
        } finally {
            PlanRProduction.reset()
        }
    }

    @Test fun transportSeparatesVerifiedOptionalRetirementFromForegroundFailure() {
        val trial = PlanRProduction.Trial(1, PlanRProductionProfile.STANDARD)
        val optional = OptionalGroupReceipt().apply { retire() }
        val promoted = OptionalGroupReceipt().apply { promote(); retire(); seal() }
        val retiredTooLate = OptionalGroupReceipt()
        fun failed(role: PlanVRequestRole, receipt: OptionalGroupReceipt?, bytes: Long) {
            trial.opened()
            trial.record("h2", bytes, 10, 2, false, true, failureKind = "INTERRUPTED_IO",
                role = role, optionalReceipt = receipt)
        }
        failed(PlanVRequestRole.SPECULATIVE, optional, 32)
        failed(PlanVRequestRole.SPECULATIVE, promoted, 64)
        failed(PlanVRequestRole.SPECULATIVE, retiredTooLate, 96)
        failed(PlanVRequestRole.MANDATORY, optional, 128)
        retiredTooLate.retire()
        retiredTooLate.seal()
        fun verified() = trial.snapshot().getJSONObject("requestTraffic").getJSONObject("verifiedRetiredOptional")
        assertEquals(0L, verified().getLong("requests"))
        optional.seal()
        assertEquals(1L, verified().getLong("requests"))
        assertEquals(32L, verified().getLong("bodyBytes"))
        val result = trial.snapshot()
        assertEquals(4L, result.getLong("failed"))
        assertEquals(0L, result.getLong("inFlight"))
        val byRole = result.getJSONObject("requestTraffic").getJSONObject("byRoleAtOpen")
        val mandatory = byRole.getJSONObject("MANDATORY").getJSONObject("cancellationsOrInterrupts")
        val speculative = byRole.getJSONObject("SPECULATIVE").getJSONObject("cancellationsOrInterrupts")
        assertEquals(1L, mandatory.getLong("requests"))
        assertEquals(128L, mandatory.getLong("bodyBytes"))
        assertEquals(3L, speculative.getLong("requests"))
        assertEquals(192L, speculative.getLong("bodyBytes"))
    }

    @Test fun allSeventeenProfilesRemainExplicitAndProgressiveIsNotFiniteOnly(){
        assertEquals(17,PlanRProductionProfile.entries.size)
        assertEquals(setOf(PlanRProductionProfile.NO_PREFETCH,PlanRProductionProfile.NO_REUSE,
            PlanRProductionProfile.SOURCE_ORDER,PlanRProductionProfile.FULL_RUST_PROOF,
            PlanRProductionProfile.RANGE_2,PlanRProductionProfile.RANGE_4),
            PlanRProductionProfile.entries.filter{it.requiresFiniteClear}.toSet())
        assertFalse(PlanRProductionProfile.PROGRESSIVE_NATIVE.requiresFiniteClear)
        assertFalse(PlanRProductionProfile.NO_EARLY_INSPECTION.requiresFiniteClear)
    }
    @Test fun transferSampleCapAndQuantilesAreExplicit(){
        val trial=PlanRProduction.Trial(1,PlanRProductionProfile.STANDARD)
        repeat(4100){i->
            trial.opened()
            trial.record("h2",1,i.toLong()+1,i.toLong(),true,false)
        }
        trial.opened()
        trial.record("h2",1,99999,0,false,true)
        val result=trial.snapshot()
        assertEquals(4100L,result.getLong("eligibleTransferSampleCount"))
        assertEquals(4096,result.getInt("transferSampleCount"))
        assertEquals(4L,result.getLong("transferSamplesOmitted"))
        assertEquals(2048L,result.getLong("transferP50Ms"))
        assertEquals(4096,result.getJSONArray("rawTransferMs").length())
        assertEquals("FIRST_4096_SUCCESSFUL_NONEMPTY_COMPLETIONS",result.getString("transferSamplePolicy"))
    }
    @Test fun independentPrefixProofProbeIsBoundedAndProfileScoped(){
        val trial=PlanRProduction.Trial(1,PlanRProductionProfile.PROGRESSIVE_NATIVE)
        repeat(3){assertTrue(trial.claimPrefixUnitProbe());trial.recordPrefixUnitProbe(0)}
        assertFalse(trial.claimPrefixUnitProbe())
        val passed=PlanRProduction.Trial(2,PlanRProductionProfile.PROGRESSIVE_NATIVE)
        assertTrue(passed.claimPrefixUnitProbe())
        passed.recordPrefixUnitProbe(512)
        assertFalse(passed.claimPrefixUnitProbe())
        assertEquals(1L,passed.snapshot().getLong("prefixIndependentUnitProofs"))
        assertEquals(512L,passed.snapshot().getLong("prefixIndependentUnitBytes"))
        assertFalse(PlanRProduction.Trial(3,PlanRProductionProfile.STANDARD).claimPrefixUnitProbe())
    }
    @Test fun observedFallbackCannotQualifyRequestedProvider(){
        val trial=PlanRProduction.Trial(1,PlanRProductionProfile.RUST_HTTP2)
        trial.opened()
        trial.record("h2",1024,10,1,true,false,fallbackRoute=true)
        val fallback=trial.snapshot()
        assertEquals(0L,fallback.getLong("protocolMatchedRequests"))
        assertEquals(1L,fallback.getLong("protocolFallbackOrUnknown"))
        assertEquals(1L,fallback.getJSONObject("actualProtocols").getLong("h2"))
        trial.opened()
        trial.record("h2",1024,10,1,true,false)
        assertEquals(1L,trial.snapshot().getLong("protocolMatchedRequests"))
    }
    @Test fun transportTrialIsBoundToExactSourceOwner(){
        try {
            val first=PlanRProduction.select(PlanRProductionProfile.HTTP1)
            assertSame(first,PlanRProduction.mediaTrial(first))
            assertNull(PlanRProduction.mediaTrial(null))
            val replacement=PlanRProduction.select(PlanRProductionProfile.RUST_HTTP1)
            assertNull(PlanRProduction.mediaTrial(first))
            assertSame(replacement,PlanRProduction.mediaTrial(replacement))
            val standard=PlanRProduction.select(PlanRProductionProfile.STANDARD)
            assertSame(standard,PlanRProduction.mediaTrial(first))
        }finally{PlanRProduction.reset()}
    }
    @Test fun onlyBeforeRequestAdmissionErrorsPermitOrdinaryFallback(){
        for(code in -8L..0L)assertEquals(code == -4L || code == -7L,PlanRProduction.canUseNativeAdmissionFallback(code))
    }
    @Test fun rustAndAndroidTransportProfilesAreDistinct(){
        val rust=PlanRProductionProfile.entries.filter{it.rustProtocol>0}
        assertEquals(listOf(1,2,3),rust.map{it.rustProtocol})
        assertTrue(rust.all{it.transportTrial})
        assertEquals(7,PlanRProductionProfile.entries.count{it.transportTrial})
        assertFalse(PlanRProductionProfile.STANDARD.transportTrial)
        assertFalse(PlanRProductionProfile.PROGRESSIVE_NATIVE.transportTrial)
    }

    @Test fun rejectedRangeProofsBoundExtraProbesButBusyLanesDoNotConsumeBudget(){
        val trial=PlanRProduction.Trial(1,PlanRProductionProfile.RANGE_4)
        repeat(8){trial.rangeDeclined("RANGE_LANE_BUSY")}
        assertTrue(trial.rangeProbeAllowed())
        trial.rangeDeclined("STRONG_ETAG_MISSING",proofFailure=true)
        assertTrue(trial.rangeProbeAllowed())
        trial.rangeDeclined("STATUS_NOT_206",proofFailure=true)
        assertFalse(trial.rangeProbeAllowed())
        assertTrue(PlanRProduction.Trial(2,PlanRProductionProfile.RANGE_4).rangeProbeAllowed())
    }
    @Test fun terminalNativeHttp3FailureIsScopedAndNeverClaimsSuccessfulHttp3(){
        val trial=PlanRProduction.Trial(1,PlanRProductionProfile.RUST_HTTP3)
        assertFalse(trial.failStrictHttp3Startup("HTTP 403"))
        assertNull(trial.terminalStartupFailure)
        assertTrue(trial.failStrictHttp3Startup("Native media transport unavailable"))
        assertEquals("Native media transport unavailable",trial.terminalStartupFailure)
        val other=PlanRProduction.Trial(2,PlanRProductionProfile.RUST_HTTP2)
        assertFalse(other.failStrictHttp3Startup("Native media timeout"))
        assertNull(other.terminalStartupFailure)
    }
    @Test fun cronetH2AndH3AreDistinctAndConcurrencyIsRecorded(){
        val h2=PlanRProduction.Trial(1,PlanRProductionProfile.CRONET_HTTP2)
        val h3=PlanRProduction.Trial(2,PlanRProductionProfile.HTTP3)
        h2.recordCronetSocket(true);h2.recordCronetSocket(false)
        assertEquals(2L,h2.snapshot().getJSONObject("cronetSocketEvents").getLong("finishedRequestSamples"))
        assertEquals(1L,h2.snapshot().getJSONObject("cronetSocketEvents").getLong("socketReused"))
        h2.opened();h2.opened()
        h2.record("h2",100,10,1,true,false)
        h2.record("h3",100,10,1,true,false)
        assertEquals(2L,h2.snapshot().getLong("peakConcurrentRequests"))
        assertEquals(1L,h2.snapshot().getLong("protocolMatchedRequests"))
        assertEquals(1L,h2.snapshot().getLong("protocolFallbackOrUnknown"))
        h3.opened();h3.record("h2",100,10,1,true,false)
        assertEquals(0L,h3.snapshot().getLong("protocolMatchedRequests"))
    }
}
