package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanRBenchmarkQualificationTest {
    @Test fun severeSceneLossIsDetectedEvenWithHealthyDecoderThroughput() {
        assertEquals("SEVERE_COMPOSITOR_FRAME_LOSS",
            PlanRBenchmarkQualification.sceneSubmissionStatus(248, 45, 5_000, 120.0))
        assertNull(PlanRBenchmarkQualification.sceneSubmissionStatus(248, 245, 5_000, 120.0))
        assertNull(PlanRBenchmarkQualification.sceneSubmissionStatus(500, 145, 5_000, 30.0))
    }

    @Test fun frozenAndMissingCountersAreNotQualified(){
        assertEquals("STALL_OBSERVED",PlanRBenchmarkQualification.playbackStatus(60_000,0,0))
        assertEquals("STALL_OBSERVED",PlanRBenchmarkQualification.playbackStatus(60_000,60_000,0))
        assertEquals("INCONCLUSIVE_DECODER_COUNTER",PlanRBenchmarkQualification.playbackStatus(60_000,60_000,-1))
        assertEquals("INCOMPLETE_WINDOW",PlanRBenchmarkQualification.playbackStatus(100,100,1))
        assertNull(PlanRBenchmarkQualification.playbackStatus(60_000,32_000,1_600))
    }
    @Test fun coldProgressiveProofIsQualifiedWithoutClaimingDirectNative(){
        fun classify(steady:Map<String,Long>,startup:Map<String,Long>,fallbacks:Long=0L)=
            PlanRBenchmarkQualification.progressiveStatus({steady[it]?:0L},{startup[it]?:0L},fallbacks)
        assertEquals("MEASURED_PROTECTED_COLD_DIFFERENTIAL_PICTURES",
            classify(mapOf("protectedColdProgressivePictures" to 5L),emptyMap()))
        assertEquals("MEASURED_PROTECTED_COLD_DIFFERENTIAL_PICTURES_STARTUP_ONLY",
            classify(emptyMap(),mapOf("protectedColdProgressivePictures" to 5L)))
        assertEquals("MEASURED_PROTECTED_COLD_DIFFERENTIAL_PREFIX_STARTUP_ONLY",
            classify(emptyMap(),mapOf("protectedColdProgressiveFragments" to 1L)))
        assertEquals("MEASURED_PROTECTED_NATIVE_PICTURES",
            classify(mapOf("protectedProgressivePictures" to 2L),mapOf("protectedColdProgressivePictures" to 5L)))
        assertEquals("INCONCLUSIVE_NATIVE_FALLBACK",
            classify(mapOf("protectedColdProgressivePictures" to 5L),emptyMap(),1L))
        assertEquals("INCONCLUSIVE_NATIVE",classify(emptyMap(),emptyMap()))
        assertEquals("MEASURED_COMPLETE_INPUT_STARTUP_ONLY",
            classify(emptyMap(),mapOf("progressiveExactProofs" to 1L)))
    }
    @Test fun protocolAndNativeUseOnlyCompletedWindowEvidence(){
        val q=PlanRBenchmarkQualification
        assertEquals("MEASURED",q.protocolStatus(3,2,0,0,0,0))
        assertEquals("MEASURED_STARTUP_ONLY",q.protocolStatus(3,2,1,0,0,0))
        assertEquals("MEASURED_STARTUP_ONLY",q.protocolStatus(0,2,0,1,0,0))
        assertEquals("MEASURED_STEADY_ONLY_STARTUP_UNQUALIFIED",q.protocolStatus(3,2,1,1,1,1))
        assertEquals("INCONCLUSIVE_PROTOCOL",q.protocolStatus(0,0,0,0,0,0))
        assertEquals("MEASURED",q.nativeStatus(2,1,0))
        assertEquals("MEASURED_STARTUP_ONLY",q.nativeStatus(0,1,0))
        assertEquals("INCONCLUSIVE_NATIVE",q.nativeStatus(2,1,1))
        assertEquals("INCONCLUSIVE_NATIVE",q.nativeStatus(0,0,0))
    }
    @Test fun evidenceCannotComeFromLaterSeek(){
        assertEquals("MEASURED",PlanRBenchmarkQualification.evidenceStatus(1,0,"ABSENT"))
        assertEquals("MEASURED_STARTUP_ONLY",PlanRBenchmarkQualification.evidenceStatus(0,1,"ABSENT"))
        assertEquals("ABSENT",PlanRBenchmarkQualification.evidenceStatus(0,0,"ABSENT"))
    }

    @Test fun startupFailuresDoNotEraseCleanSteadyEvidenceOrQualifyStartup(){
        val q=PlanRBenchmarkQualification
        assertEquals("MEASURED_STEADY_ONLY_STARTUP_UNQUALIFIED",q.protocolStatus(85,39,2,2,2,2))
        assertEquals("MEASURED_STEADY_ONLY_STARTUP_UNQUALIFIED",q.protocolStatus(90,41,3,3,3,3))
        assertEquals("INCONCLUSIVE_PROTOCOL",q.protocolStatus(85,39,3,3,2,2))
        assertEquals("MEASURED_STEADY_ONLY_STARTUP_UNQUALIFIED",q.nativeStatus(15,1,1,1))
        assertEquals("INCONCLUSIVE_NATIVE",q.nativeStatus(15,1,2,1))
        assertEquals("INCONCLUSIVE_NATIVE_FALLBACK",q.progressiveStatus({0L},{0L},1,1))
        assertEquals("MEASURED_NETWORK_PREFIX_STEADY_ONLY_STARTUP_UNQUALIFIED",
            q.progressiveStatus({if(it=="networkProgressiveProofs")1L else 0L},{0L},1,1))
    }
    @Test fun differentNetworkIsNotMatchedComparison(){
        val q=PlanRBenchmarkQualification
        assertEquals("MATCHED_TRANSPORT",q.networkStatus("WIFI",listOf("WIFI","WIFI")))
        assertEquals("DIFFERENT_FROM_BASELINE",q.networkStatus("WIFI",listOf("CELLULAR","CELLULAR")))
        assertEquals("CHANGED_DURING_WINDOW",q.networkStatus("WIFI",listOf("WIFI","CELLULAR")))
        assertEquals("UNKNOWN",q.networkStatus("WIFI",listOf("WIFI",null)))
        assertEquals("UNKNOWN",q.networkStatus(null,listOf("WIFI")))
    }
}
