package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanA25PlayerComparisonTest {
    @Test fun ordinaryProgrammeAndVideoOnlyCannotJointlyCertifyAnAudibleCameraSwitch() {
        val digest = "b".repeat(64)
        val camera = JSONObject().put("result","MATCHED_CAMERA_CUTOVER_SCREEN")
            .put("boundaryUs",1_000_000L).put("sha256",digest)
        fun arms(first:Boolean) = org.json.JSONArray().also { a ->
            PlanA25PlayerComparison.order(first,2).forEach { rust ->
                a.put(JSONObject().put("arm",if (rust) "RUST_NDK" else "MEDIA3")
                    .put("result","OBSERVED").put("cameraCutoverObserved",true)
                    .put("sinkUnderruns",0).put("lastOldCameraPtsUs",980000L)
                    .put("firstNewCameraPtsUs",1000000L).put("releaseRequestGapUs",20000L)
                    .put("elapsedMs",2000L).put("firstNewCameraReleaseRequestMs",1020L))
            }
        }
        val remote=arms(false)
        val av=JSONObject().put("result","MATCHED_PROGRAMME_AV_SCREEN")
            .put("arms",arms(true)).put("http",JSONObject().put("arms",remote))
        fun matched()=PlanA25PlayerComparison.cameraWithProgramme(camera,av)
        assertFalse(matched())
        av.put("cameraCutoverUs",1_000_000L).put("cameraVideoSha256","c".repeat(64))
        assertFalse(matched())
        av.put("cameraVideoSha256",digest)
        assertTrue(matched())
        remote.getJSONObject(3).put("sinkUnderruns",1)
        assertFalse(matched())
        remote.getJSONObject(3).put("sinkUnderruns",0).put("releaseRequestGapUs",2_000_000)
        assertFalse(matched())
        remote.getJSONObject(3).put("releaseRequestGapUs",20000L).remove("cameraCutoverObserved")
        assertFalse(matched())
    }

    private fun arm(thermal: Int = 1) = JSONObject()
        .put("result", "OBSERVED")
        .put("decoderInitializations",1)
        .put("codecActual", "hardware")
        .put("thermalStart", thermal)
        .put("thermalEnd", thermal)
        .put("elapsedMs", 2000)
        .put("processCpuMs", 800)

    @Test fun offPreservesActualHeatWithoutExcludingOtherwiseValidPairs() {
        for (status in -1..6) {
            val a = arm(status).put("thermalPlaybackAdaptation", false)
            val b = arm(6).put("thermalPlaybackAdaptation", false).put("thermalChangedDuringArm", true)
            assertNull(PlanA25PlayerComparison.rejection(a, b))
            assertEquals(status, a.getInt("thermalStart"))
            assertEquals("INVALID_TIMER", PlanA25PlayerComparison.rejection(a, b.put("elapsedMs", 0)))
            assertNotNull(PlanA25PlayerComparison.rejection(arm(status), arm(6)))
        }
    }

    @Test fun emptyOrExtraPairsCannotQualifyTheComparison() {
        val report = org.json.JSONObject()
        check(PlanA25PlayerComparison.coverage(report).getInt("missingPairs")==17)
        val rows = org.json.JSONArray()
        repeat(6) { rows.put(org.json.JSONObject().put("status","MATCHED_SCREEN_ONLY")) }
        report.put("pairs",rows)
        val summary = PlanA25PlayerComparison.coverage(report)
        check(summary.getInt("matchedScoredPairs")==4)
        check(summary.getInt("missingPairs")==12)
        check(summary.getInt("unexpectedPairs")==1)
    }

    @Test fun media3ImmediateSurfaceReleaseMustUseActualStamp() {
        fun verify(stale:Boolean):String? {
            val trace=SeekTextureTrace()
            listOf(1_000_000L, 8_000_000L, 8_020_000L, 2_000_000L, 2_020_000L).forEachIndexed { i, pts ->
                val planned=1000L+i*50
                trace.scheduled(planned,pts)
                trace.immediateRelease(planned+1)
                trace.updated(if(stale) planned else planned+1)
            }
            return trace.verify(false,longArrayOf(1_000_000,8_020_000),
                longArrayOf(8_000_000,2_000_000),LongArray(2))
        }
        assertNull(verify(false))
        assertEquals("SEEK_TEXTURE_TIMESTAMP_UNMATCHED",verify(true))
    }

    @Test fun seekTexturesMustFollowTargetsAndAdvanceOnTheExactEngineClock() {
        fun verify(ndk:Boolean,frames:List<Long>,wrongClock:Boolean=false):String? {
            val trace=SeekTextureTrace()
            frames.forEachIndexed { index, pts ->
                val stamp=450_000_000_000L+index*20_000_000L
                if (!ndk) trace.scheduled(stamp,pts)
                trace.updated((if (ndk) pts*1000 else stamp)+if (wrongClock) 1 else 0)
            }
            return trace.verify(ndk,longArrayOf(1_000_000,9_000_000),
                longArrayOf(8_000_000,2_000_000),LongArray(2))
        }
        for (ndk in listOf(false,true)) {
            val frames=listOf(1_000_000L)+(8_000_000L..9_000_000L step 20_000L)+listOf(2_000_000L,2_020_000L)
            assertNull(verify(ndk,frames))
            if (ndk) {
                assertNull(verify(true,listOf(0L)+frames))
                val opening = SeekTextureTrace()
                opening.updated(1L)
                frames.forEach { opening.updated(it*1000L) }
                assertNull(opening.verify(true,longArrayOf(1_000_000,9_000_000),
                    longArrayOf(8_000_000,2_000_000),LongArray(2)))
                opening.updated(1L)
                assertEquals("SEEK_TEXTURE_CLOCK_UNVERIFIED", opening.verify(true,
                    longArrayOf(1_000_000,9_000_000),longArrayOf(8_000_000,2_000_000),LongArray(2)))
                assertNotNull(verify(true,frames+0L))
            }
            assertNotNull(verify(ndk,frames,true))
            assertNotNull(verify(ndk,frames.dropLast(1)))
            assertNotNull(verify(ndk,frames.toMutableList().apply { add(1,5_000_000) }))
            assertNotNull(verify(ndk,frames.toMutableList().apply { add(4,5_000_000) }))
            assertNotNull(verify(ndk,frames+1_000_000L))
            assertNotNull(verify(ndk,frames+5_000_000L))
        }
    }

    @Test fun rapidSeekSupersedesMiddleGroupInBothDirections() {
        val plan=PlanA25PlayerComparison.RapidSeek(5_760_000,11_300_000,17_300_000)
        assertArrayEquals(longArrayOf(1_440_000,14_300_000),plan.triggers())
        assertArrayEquals(longArrayOf(12_800_000,2_880_000),plan.targets())
        assertEquals(8_530_000L,plan.obsolete())
        assertTrue(plan.targets().none { PlanA25PlayerComparison.targetFrame(it,plan.obsolete()) })
        assertThrows(IllegalArgumentException::class.java) {
            PlanA25PlayerComparison.RapidSeek(1_000_000,2_000_000,2_499_999)
        }
    }

    @Test fun phaseTrialRequiresMovingOutputAndMatchedReadAhead() {
        fun sample(bytes:Long) = arm().put("httpFaultMode","DURING_OUTPUT")
            .put("httpPausePlacement","DURING_TEXTURE_OUTPUT").put("httpPacedBandwidthBps",8_000_000)
            .put("httpQueueSampleNs",1000).put("decoderInitializations",1)
            .put("httpClientScope", ReplayBufferWindow.SCOPE).put("httpClientHighUs",200_000)
            .put("httpClientSamples",10).put("httpClientPrefixEnd",970).put("httpClientLastSampleEnd",940)
            .put("httpInterruptionAtBytes",bytes).put("httpFaultFileOffset",bytes)
            .also { PlanA25PlayerComparison.recordQueue(it,longArrayOf(10_000,70_000,150_000)) }
        assertEquals("HTTP_CODEC_WINDOW_MISSING",PlanA25PlayerComparison.rejection(sample(0),sample(0).put("httpCodecQueuedUs",-1)))
        assertEquals("HTTP_CODEC_CLOCK_UNMATCHED",PlanA25PlayerComparison.rejection(sample(0),sample(0).put("httpCodecClockUs",160_001)))
        assertEquals("HTTP_CODEC_BUFFER_UNMATCHED",PlanA25PlayerComparison.rejection(sample(0),sample(0).put("httpCodecQueuedUs",140_001)))
        assertNull(PlanA25PlayerComparison.rejection(sample(1000), sample(2000)))
        for ((field, bad) in listOf("httpClientHighUs" to 138_999,"httpQueueSampleNs" to 5_000_001,"decoderInitializations" to 2,"httpClientSamples" to 0,
                "httpClientPrefixEnd" to 939,"httpClientHighUs" to 10_000_001)) {
            assertEquals("HTTP_CLIENT_WINDOW_MISSING",PlanA25PlayerComparison.rejection(sample(1000),sample(2000).put(field,bad)))
        }
        assertEquals("HTTP_CLIENT_BUFFER_UNMATCHED",PlanA25PlayerComparison.rejection(sample(1000),
            sample(2000).put("httpClientHighUs",260_001)))
        assertEquals("HTTP_READ_AHEAD_UNMATCHED",PlanA25PlayerComparison.rejection(sample(1000), sample(300000)))
        assertEquals("HTTP_FAULT_MODE_MISMATCH",PlanA25PlayerComparison.rejection(sample(1000),sample(1000).put("httpFaultMode","BYTE")))
    }

    @Test fun resumeRequiresSameSampleSourceAndCompleteBalancedWarmPairs() {
        val old=JSONObject().put("result","INCOMPLETE").put("probeSchema",31)
            .put("sourceSha","a".repeat(40)).put("apkSha256","b".repeat(64))
            .put("sampleSha256","c".repeat(64)).put("sourceIdentity","d".repeat(64))
            .put("requestedCodec","hevc").put("device","phone").put("feedCount",4)
            .put("group",10).put("sampleFrames",288).put("sampleDurationUs",5760000)
        val previous=java.util.UUID.randomUUID().toString()
        old.put("token",previous).put("rustFirst",false)
        val now=JSONObject(old.toString()).put("result","IN_PROGRESS").put("sampleDurationUs",5760000L)
        assertFalse(PlanA25PlayerComparison.resumeScope(old,now))
        now.put("token",java.util.UUID.randomUUID().toString())
        assertTrue(PlanA25PlayerComparison.resumeScope(old,now))
        assertFalse(PlanA25PlayerComparison.resumeScope(old,now.put("group",11)))
        val a=arm().put("arm","MEDIA3").put("cohort","WARM")
        val b=arm().put("arm","RUST_NDK").put("cohort","WARM")
        assertTrue(PlanA25PlayerComparison.reusableWarmPair(a,b,false,1))
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,b.put("decoderInitializations",2),false,1))
        b.put("decoderInitializations",1)
        a.put("originRun",previous)
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,b,false,1))
        b.put("originRun",now.getString("token"))
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,b,false,1))
        b.put("originRun",previous)
        assertTrue(PlanA25PlayerComparison.reusableWarmPair(a,b,false,1))
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,b,true,1))
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,null,false,1))
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,b,false,2))
        assertFalse(PlanA25PlayerComparison.reusableWarmPair(a,b.put("cohort","INITIAL_PAIR"),false,1))
        assertEquals("THERMAL_STRESS_ONLY",PlanA25PlayerComparison.rejection(arm(3),arm(3)))
    }

    @Test fun repeatedSetupAndHalfPairInterruptionPreserveOriginalWarmPairOnly() {
        fun setup()=JSONObject().put("result","IN_PROGRESS").put("probeSchema",31)
            .put("token",java.util.UUID.randomUUID().toString()).put("sourceSha","a".repeat(40))
            .put("sourceIdentity","b".repeat(64)).put("requestedCodec","hevc")
            .put("device","phone").put("feedCount",4).put("group",10)
        fun capture(s:JSONObject)=s.put("sampleSha256","c".repeat(64)).put("apkSha256","d".repeat(64))
            .put("sampleFrames",288).put("sampleDurationUs",5760000L).put("rustFirst",true)
        val pair=org.json.JSONArray().put(JSONObject()).put(JSONObject())
            .put(arm().put("arm","MEDIA3").put("cohort","WARM"))
            .put(arm().put("arm","RUST_NDK").put("cohort","WARM"))
        val first=capture(setup()).put("result","INCOMPLETE").put("arms",pair)
        fun restart(old:JSONObject)=setup().also {
            it.put("pendingWarm",checkNotNull(PlanA25PlayerComparison.pendingWarm(JSONObject(old.toString()),it)))
        }
        val early=restart(restart(first))
        assertFalse(early.has("arms"))
        assertFalse(early.getJSONObject("pendingWarm").has("pendingWarm"))
        val half=capture(early).put("arms",org.json.JSONArray().put(JSONObject()).put(JSONObject()).put(JSONObject()))
        val next=restart(half)
        val candidate=next.getJSONObject("pendingWarm")
        val rows=candidate.getJSONArray("arms")
        assertTrue(rows.isNull(0) && rows.isNull(1))
        assertEquals(first.getString("token"),rows.getJSONObject(2).getString("originRun"))
        assertTrue(PlanA25PlayerComparison.reusableWarmPair(rows.getJSONObject(2),rows.getJSONObject(3),false,1))
        assertTrue(PlanA25PlayerComparison.resumeScope(candidate,capture(next)))
        assertFalse(PlanA25PlayerComparison.resumeScope(candidate,next.put("sampleSha256","e".repeat(64))))
        assertNull(PlanA25PlayerComparison.pendingWarm(first,setup().put("group",11)))
        assertNull(PlanA25PlayerComparison.pendingWarm(first.put("result","COMPLETE_SCREEN_ONLY"),setup()))
    }

    @Test fun balancesWarmArmOrderAfterInitialPair() {
        for (rustFirst in listOf(false, true)) {
            val pairs = PlanA25PlayerComparison.order(rustFirst, 5).toList().chunked(2)
            assertEquals(2, pairs.drop(1).count { it.first() })
            assertTrue(pairs.all { it.first() != it.last() })
        }
    }

    @Test fun rejectsThermalExcursionsEvenWithEqualEndpoints() {
        assertNull(PlanA25PlayerComparison.rejection(arm(), arm()))
        assertEquals("THERMAL_MISMATCH_OR_DRIFT", PlanA25PlayerComparison.rejection(
            arm().put("thermalChangedDuringArm", true), arm()
        ))
        assertEquals("THERMAL_MISMATCH_OR_DRIFT", PlanA25PlayerComparison.rejection(arm(), arm(2)))
        assertEquals("CODEC_MISMATCH", PlanA25PlayerComparison.rejection(arm(), arm().put("codecActual", "other")))
        assertEquals("INVALID_TIMER", PlanA25PlayerComparison.rejection(arm(), arm().put("elapsedMs", 0)))
    }

    @Test fun adaptiveProbeRequiresThreeOrderedOutputSizesWithoutReopening() {
        val runs = LongArray(4)
        for(width in listOf(1920,1920,960,960,1920)) PlanA25PlayerComparison.observeWidth(runs,width)
        assertTrue(PlanA25PlayerComparison.continuousResize(runs,1920,960,1))
        assertFalse(PlanA25PlayerComparison.continuousResize(runs,1920,960,2))
        PlanA25PlayerComparison.observeWidth(runs,960)
        assertFalse(PlanA25PlayerComparison.continuousResize(runs,1920,960,1))
    }

    @Test fun rendererOriginIsRemovedExactlyOnce() {
        assertEquals(15605L,PlanA25PlayerComparison.audioStreamUs(1_000_000_015_605L,1_000_000_000_000L))
        assertEquals(15605L,PlanA25PlayerComparison.audioStreamUs(15605L,0L))
        assertEquals(-1L,PlanA25PlayerComparison.audioStreamUs(2,3))
        assertEquals(-1L,PlanA25PlayerComparison.audioStreamUs(Long.MIN_VALUE,0))
    }

    @Test fun faultsMustBeAtTheSameFileByteAndPhase() {
        val a=arm().put("httpFaultFileOffset",20).put("httpPausePlacement","BEFORE_FIRST_TEXTURE")
        val b=arm().put("httpFaultFileOffset",21).put("httpPausePlacement","DURING_TEXTURE_OUTPUT")
        assertEquals("HTTP_FAULT_PHASE_MISMATCH",PlanA25PlayerComparison.rejection(a,b))
        b.put("httpPausePlacement","BEFORE_FIRST_TEXTURE")
        assertEquals("HTTP_FAULT_BYTE_MISMATCH",PlanA25PlayerComparison.rejection(a,b))
        assertNull(PlanA25PlayerComparison.rejection(a,b.put("httpFaultFileOffset",20)))
        assertEquals("HTTP_ORIGIN_FAILURE",PlanA25PlayerComparison.rejection(a,b.put("httpOriginErrors",1)))
    }

    @Test fun seekScriptExercisesBothDirectionsAndRejectsWrongFrames() {
        val triggers = PlanA25PlayerComparison.seekTriggers(6_000_000)
        val targets = PlanA25PlayerComparison.seekTargets(6_000_000)
        assertTrue(targets[0] > triggers[0])
        assertTrue(targets[1] < triggers[1])
        assertFalse(PlanA25PlayerComparison.targetFrame(targets[0], triggers[0]))
        assertFalse(PlanA25PlayerComparison.targetFrame(targets[1], triggers[1]))
        assertTrue(PlanA25PlayerComparison.targetFrame(targets[1], targets[1] + 20_000))
    }

    @Test fun programmePairRequiresMatchedPcmAndActualSinkProgress() {
        val media = arm().put("sampleRate", 48_000).put("channels", 2).put("firstSinkProgressMs", 80)
        val rust = arm().put("sampleRate", 48_000).put("channels", 2).put("firstSinkProgressMs", 100)
        assertNull(PlanA25PlayerComparison.audioRejection(media, rust))
        assertEquals("PCM_OUTPUT_FORMAT_MISMATCH", PlanA25PlayerComparison.audioRejection(media, rust.put("channels", 1)))
        assertEquals("SINK_PROGRESS_UNVERIFIED", PlanA25PlayerComparison.audioRejection(media,
            rust.put("channels", 2).put("firstSinkProgressMs", -1)))
    }

    @Test fun cameraCutoverRequiresFramesOnBothSidesOfTheExactBoundary() {
        val boundary = 2_000_000L
        assertTrue(PlanA25PlayerComparison.cutoverObserved(boundary, longArrayOf(1_980_000, 2_000_000, 20_000, 2100)))
        assertFalse(PlanA25PlayerComparison.cutoverObserved(boundary, longArrayOf(1_980_000, 2_125_000, 15_000, 2100)))
        assertFalse(PlanA25PlayerComparison.cutoverObserved(boundary, longArrayOf(-1, 2_000_000, 20_000, 2100)))
    }

    @Test fun programmeAvRequiresAudioCoverageAndMeasuredSynchronization() {
        assertTrue(PlanA25PlayerComparison.avFixtureCovered(50, 40, 1_000_000, 20_000, 1_010_000))
        assertFalse(PlanA25PlayerComparison.avFixtureCovered(50, 40, 1_000_000, 80_000, 1_100_000))
        assertFalse(PlanA25PlayerComparison.avFixtureCovered(50, 40, 1_000_000, 20_000, 999_999))
        assertTrue(PlanA25PlayerComparison.avClockObserved(50, 50, 49, 20_000, 70))
        assertFalse(PlanA25PlayerComparison.avClockObserved(50, 50, 39, 20_000, 70))
        assertFalse(PlanA25PlayerComparison.avClockObserved(50, 50, 50, 120_001, 70))
        assertFalse(PlanA25PlayerComparison.avClockObserved(50, 50, 50, 20_000, -1))
    }
}
