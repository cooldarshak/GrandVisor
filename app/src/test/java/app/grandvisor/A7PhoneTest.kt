package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.ArchiveStartupClock
import app.grandvisor.tiled.ArchiveVideoSplice
import app.grandvisor.tiled.PlanRRangeReader
import app.grandvisor.tiled.progressiveMovingParentEligible
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class A7PhoneTest {
    @Test fun cleanupKeepsWorkingRenditionsWithoutUpgradingDirectorCameras() {
        val installed = mapOf("main" to 1080,"fixed" to 540,"other" to 540,
            "one" to 270,"two" to 270,"three" to 270)
        val desired = mapOf("main" to 1080,"fixed" to 540,"one" to 1080,"two" to 1080)
        fun reduce(next: Map<String,Int>, same: Boolean = true, programme: String? = "main") =
            CameraDemand.retirementHeights(installed,next,setOf("fixed"),programme,same)
        assertEquals(installed - setOf("other","three"), reduce(desired))
        assertEquals(mapOf("main" to 1080, "one" to 270),reduce(mapOf("main" to 0,"one" to 0)))
        assertTrue(reduce(desired, false).isEmpty())
        assertTrue(reduce(desired, programme = "other").isEmpty())
        assertTrue(reduce(desired + ("fixed" to 1080)).isEmpty())
        assertTrue(reduce(desired + ("main" to 720)).isEmpty())
        assertTrue(reduce(desired + ("absent" to 1080)).isEmpty())
        assertTrue(reduce(installed).isEmpty())
        assertTrue(reduce(mapOf("main" to 1080)).isEmpty())
    }

    @Test fun coldAtlasRetryProtectsProgrammeHostAndEveryPin() {
        val desired = listOf("main","host","one","two").associateWith { 1080 }
        fun eligible(next: Map<String,Int>, programme: String? = "main") =
            CameraDemand.coldFitCandidates(next,desired.keys,setOf("one"),programme,"host")
        assertEquals(setOf("two"),eligible(desired))
        assertTrue(eligible(desired, null).isEmpty())
        assertTrue(eligible(desired - "main").isEmpty())
        assertTrue(eligible(desired + ("one" to 540)).isEmpty())
        assertTrue(eligible(desired - "two").isEmpty())
        assertTrue(eligible(desired + ("three" to 1080)).isEmpty())
    }

    @Test fun prioritizeIntentThenUpcomingPitsAndViewportWithSharedLimits() {
        val plan = CameraDemand.plan(listOf(1,2,3,4,5,6,7),setOf(2),listOf(4,4),3,
            listOf(2,6,1,5,7),listOf(CameraDemand.Hint(1,200),CameraDemand.Hint(5,300,true),
                CameraDemand.Hint(6,-1,true), CameraDemand.Hint(9,0)),3,2)
        assertEquals(listOf(4,3,5),plan.moving)
        assertEquals(listOf(1,6),plan.compressed)
        val reserve = 2 * PickerPredecode.MIN_BUFFER_MS
        assertEquals(4,CameraDemand.lanes(reserve,0,0,false,false,4))
        assertEquals(1,CameraDemand.lanes(reserve,0,0,true,false,4))
        assertEquals(0,CameraDemand.lanes(reserve,1,0,false,false,4))
        assertEquals(0,CameraDemand.lanes(reserve,0,1,false,false,4))
        assertEquals(0,CameraDemand.lanes(reserve,0,0,false,true,4))
        assertEquals(0,CameraDemand.lanes(0,0,0,false,false,4))
    }

    @Test fun useOnlyAdvertisedPreviewHeightsWithinThePermittedRange() {
        assertNull(CameraDemand.smallHeight(listOf(540,720),0,1080))
        assertNull(CameraDemand.smallHeight(listOf(270,360),540,1080))
        assertEquals(360,CameraDemand.smallHeight(listOf(360,540),0,540))
        assertEquals(270,CameraDemand.smallHeight(listOf(540,270,360),0,540))
    }

    @Test fun keepPlayingRungsAndUpgradeOneCameraOnceItsSiblingsAreSafe() {
        val old = mapOf("main" to 720,"moving" to 270, "fixed" to 540)
        val target = mapOf("main" to 0,"moving" to 540,"fixed" to 1080,"new" to 0)
        assertEquals(mapOf("main" to 720,"moving" to 270),
            CameraDemand.incumbents(old,target,setOf("fixed"),true))
        assertTrue(CameraDemand.incumbents(old,target,emptySet(),false).isEmpty())
        val waiting = CameraDemand.visiblePreviews(mapOf("moving" to 270, "gone" to 270),
            setOf("fixed","new","exact"),old + mapOf("new" to 270,"exact" to 360),setOf("fixed","exact")) { 540 }
        assertEquals(mapOf("moving" to 270,"new" to 270),waiting)
        assertEquals("new",CameraDemand.nextUpgrade(waiting,mapOf("moving" to 1)))
        assertNull(CameraDemand.nextUpgrade(waiting,mapOf("moving" to 2, "new" to 2)))
        assertEquals(mapOf("new" to 270),CameraDemand.visiblePreviews(waiting,emptySet(),
            mapOf("moving" to 540, "new" to 270), emptySet()) { 1080 })
    }

    @Test fun trialsUseAllQuartersOfMeasuredWindowsAndNeverInventACadence() {
        val random = kotlin.random.Random(7)
        assertNull(CameraDemand.phase(listOf(0L),0,0,random))
        for (span in listOf(80L,333L,700L,1920L)) for (bucket in 0..3) {
            val phase = requireNotNull(CameraDemand.phase(listOf(2_000_000L,2_000_000L,
                (2_000+span)*1000),2_040L,bucket,random))
            assertEquals(span,phase.intervalMs)
            assertTrue(phase.targetMs in span*bucket/4 until span*(bucket+1)/4)
            assertTrue(phase.delayMs in 0L until span)
            assertEquals(phase.targetMs,(40+phase.delayMs)%span)
        }
    }

    @Test fun sampleBetweenEditsAndFenceByPlaybackEpochAndOwner() {
        val evidence = A7SessionEvidence()
        val lines = mutableListOf<String>()
        val initial = A7SessionEvidence.Sample(0L,1L,Any(),Any(),Any(),10,5L,4L,0L,2L,1L,
            1,false,true,true,false)
        evidence.observe(initial) { lines.add(it) }
        evidence.observe(initial.copy(now=250,drops=13,breaks=6,under=5)) { lines.add(it) }
        assertEquals(1L,evidence.faults)
        evidence.observe(initial.copy(now=500,clock=2)) { lines.add(it) }
        val first = lines.single { "NEW_EPOCH" in it }
        assertTrue("betweenDrops=3 betweenUnderruns=1 betweenBreaks=1" in first)
        evidence.observe(initial.copy(now=700,clock=2,decoders=2,buffering=true,counters=Any())) { lines.add(it) }
        evidence.finish("STOP") { lines.add(it) }
        assertTrue("unknown=1 drops=0" in lines.last())
        assertTrue("bufferingSamples=1 decoderMismatchSamples=1" in lines.last())
    }

    @Test fun sameTraceEarlyBodyRequiresItsRealReceipt() {
        val trace = A4SwitchTiming(0L) { 3_000_000L }
        val read = trace.Read(A4SwitchTiming.Role.VIDEO,42,1)
        read.finish(100,42L)
        val receipt = app.grandvisor.tiled.FiniteArchiveMetadataReuse.EarlyInput(5L,100)
        read.published(receipt)
        trace.reused(42,1,0,0,100,false,early=receipt)
        val timing = trace.snapshot()
            .put("atIntent",JSONObject("""{"incomingCount":1,"incomingAlreadyInstalled":0,"pendingPreviouslySelected":0,"visibleCount":1}"""))
            .put("pickerActivation",JSONObject("""{"freshOnboardAtChoice":true,"predecodeAtApply":"NONE"}"""))
            .put("verifiedReadinessAtActivation",JSONObject("""{"incomingSupply":["VIDEO"]}"""))
        val report = JSONObject("""{"addedSources":["driver"]}""").put("switchTiming",timing)
        assertEquals("FRESH_NETWORK",A7PhoneEvidence.category(report))
        val cache = timing.getJSONArray("reads").getJSONObject(1)
        cache.put("bytes",99)
        assertEquals("UNVERIFIED",A7PhoneEvidence.category(report))
        cache.put("bytes",100).remove("earlyRequestId")
        assertEquals("UNVERIFIED",A7PhoneEvidence.category(report))
        val other = A4SwitchTiming(0L) { 4_000_000L }
        other.reused(42,1,0,0,100,true,early=receipt)
        assertFalse(other.snapshot().getJSONArray("reads").getJSONObject(0).has("earlyRequestId"))
    }

    @Test fun creatingThePickerSurfaceDoesNotThrottleItsSecondFrame() {
        fun interval(opening: Boolean, workMs: Long) =
            app.grandvisor.scene.pickerIntervalNs(opening,workMs * 1_000_000L) / 1_000_000L
        assertEquals(100L,interval(true,36))
        assertEquals(100L,interval(false,1))
        assertEquals(180L,interval(false,9))
        assertEquals(720L,interval(false,36))
        assertEquals(1000L,interval(false,90))
        assertEquals(100L,interval(false,4))
    }

    @Test fun previewStripUsesOriginalAtlasSourceOrderAndNeverIncludesTheProgramme() {
        val windows = app.grandvisor.scene.previewWindows(listOf(2,1),320,90)
        val model = app.grandvisor.scene.VideoScene(320f,90f,1440,270,3,windows)
        val batch = app.grandvisor.scene.SceneTriangleBatch()
        assertTrue(batch.update(model))
        assertEquals(12,batch.vertexCount)
        assertEquals(2f/3f,batch.uv.get(0),0.003f)
        assertEquals(1f/3f,batch.uv.get(12),0.003f)
        assertEquals(160f,windows.last().x,0.01f)
        assertTrue(runCatching { app.grandvisor.scene.previewWindows(listOf(2,2),320,90) }.isFailure)
    }

    @Test fun recentMotionNeedsConsistentDecoderAndNoDrops() {
        val health=PhonePreviewHealth()
        val id=Any()
        fun advance(t:Long,frames:Int,drops:Int=0,playing:Boolean=true) =
            health.sample(t,id,frames,drops,50f,playing)
        assertFalse(advance(0,0))
        assertFalse(advance(500,25))
        assertTrue(advance(1000,50))
        assertTrue(health.ready(1100,id))
        assertFalse(health.ready(1100,Any()))
        assertFalse(health.ready(1751,id))
        assertFalse(advance(1500,75,1))
        assertFalse(advance(2500,85,1))
        assertTrue(advance(3500,135,1))
        assertFalse(advance(3700,145,1,false))
        assertFalse(health.ready(3700,id))
    }

    @Test fun oneMovingCameraBeatsAnotherEventsCachedAndColdCameras() {
        val first=DirectorShot(DirectorView.INCIDENT,listOf("1"),80L)
        val pair=DirectorShot(DirectorView.BATTLE_PAIR,listOf("2","3"),90L)
        val all=listOf(first to first.drivers,pair to pair.drivers)
        val chosen=directorMovingBatch(all,4,true,{it=="1"},{it=="3"},{false})
        assertEquals(listOf(pair to listOf("3")),chosen)
        assertTrue(A7PreviewPool.overlaps(listOf("3","4"),listOf("2","3")))
        assertFalse(A7PreviewPool.overlaps(listOf("3"),listOf("2","2","3")))
        assertFalse(A7PreviewPool.overlaps(listOf("3"),listOf("2")))
        val clock=PickerPredecode(0,5)
        clock.arm(5000,1)
        clock.installed(5000,2)
        clock.observe(5000)
        assertEquals(-1L,clock.advancingPtsUs)
        clock.observe(25000)
        assertTrue(clock.accept(3,true))
        assertTrue(clock.mayReveal(4))
        assertEquals(25000L,clock.advancingPtsUs)
    }

    @Test fun cachedCut27ProtectsUnreadWatermarkButCannotRenew() {
        // The detector fired with 986 ms left. An older read forecast
        // pointed at the next parent although all incumbents were ready.
        assertTrue(A7PreviewPool.preferIndexedParent(986,25945,1f,true))
        assertFalse(A7PreviewPool.preferIndexedParent(986,25945,1f,false))
        assertFalse(A7PreviewPool.preferIndexedParent(350,25945,1f,true))
        assertTrue(A7PreviewPool.preferIndexedParent(818, 25_945, 1f, false, queued = true, recentReadMs = 300))
        assertFalse(A7PreviewPool.preferIndexedParent(818, 25_945, 1f, false, recentReadMs = 300))
        assertFalse(A7PreviewPool.preferIndexedParent(818, 25_945, 1f, false, queued = true, recentReadMs = 500))
        assertFalse(A7PreviewPool.preferIndexedParent(818, 25_945, 1f, false, queued = true, recentReadMs = 300,
            programmeReads = 1))
        val gate=ArchiveCameraReadAhead()
        fun render(elapsed:Long):Boolean {
            gate.output(elapsed)
            gate.begin(1_950_287_000L+elapsed,elapsed,1500,true,1_950_600_000L,1_950_720_000L,true)
            return gate.deferInput()
        }
        assertFalse(render(0))
        assertTrue(render(10_000))
        assertTrue(render(80_000))
        assertTrue(render(150_000))
        assertFalse(render(160_000))
        assertFalse(render(190_000))
    }

    @Test fun televisionPoolOnlyFillsOneAlreadyReservedCellOnCapableDevices() {
        assertEquals(4, A7PreviewPool.supportedCapacity(4, television = false, constrained = false, spareCells = 0))
        assertEquals(0, A7PreviewPool.supportedCapacity(4, television = true, constrained = true, spareCells = 2))
        assertEquals(0, A7PreviewPool.supportedCapacity(4, television = true, constrained = false, spareCells = 0))
        assertEquals(0, A7PreviewPool.supportedCapacity(0, television = true, constrained = false, spareCells = 2))
        assertEquals(1, A7PreviewPool.supportedCapacity(4, television = true, constrained = false, spareCells = 2))
    }

    @Test fun singleBodyRequiresIdentityEncodingAndExactLength() {
        val headers=mapOf("Content-Length" to listOf("128"))
        assertTrue(PlanRRangeReader.singleBody(headers,128,200))
        assertFalse(PlanRRangeReader.singleBody(headers,128,206))
        assertFalse(PlanRRangeReader.singleBody(headers,123,200))
        for ((name,value) in listOf("content-length" to "128","Content-Range" to "bytes 0-127/128",
            "Content-Encoding" to "gzip","ETag" to "W/weak","Transfer-Encoding" to "chunked"))
            assertFalse(PlanRRangeReader.singleBody(headers+(name to listOf(value)),128,200))
    }

    @Test fun coldEvidenceRequiresActualIncomingTransfer() {
        val report=JSONObject("""{"addedSources":["driver"],"switchTiming":{
            "atIntent":{"incomingCount":1,"incomingAlreadyInstalled":0,"pendingPreviouslySelected":0,"visibleCount":1},
            "pickerActivation":{"freshOnboardAtChoice":true,"predecodeAtApply":"NONE"},
            "verifiedReadinessAtActivation":{"incomingSupply":["VIDEO"]},
            "reads":[{"role":"VIDEO","requestId":1,"lane":0,"bytes":100,"completed":true,"beginMs":5}]}}""")
        assertEquals("UNVERIFIED",A7PhoneEvidence.category(report))
        val timing=report.getJSONObject("switchTiming")
        timing.getJSONArray("reads").getJSONObject(0).put("lane",1)
        assertEquals("FRESH_NETWORK",A7PhoneEvidence.category(report))
        assertFalse(A7PhoneEvidence.summarize(report).getBoolean("freshUnder700WithContinuity"))
        timing.getJSONObject("atIntent").put("incomingAlreadyInstalled",1)
        timing.getJSONObject("pickerActivation").put("predecodeAtApply","ADVANCING")
        assertEquals("MOVING",A7PhoneEvidence.category(report))
    }

    @Test fun directorPromotionUsesTheSelectionTraceClock() {
        val report = JSONObject().put("input", JSONObject().put("source", "DIRECTOR_VIEW_OVERTAKES"))
            .put("switchTiming", JSONObject().put("pickerActivation", JSONObject().put("predecodeAtApply", "ADVANCING")))
            .put("outcome", "MOVING_REQUESTED_ATLAS")
            .put("hasMovingRequestedEglEdge", true)
            .put("eglMotionEvidence", "MATCHED_ATLAS_MOTION")
            .put("confirmedMovingRequestedAtlasEglMs", 47.346)
        val result = A7PhoneEvidence.summarize(report)
        assertEquals("TRACE_TO_SECOND_EGL", result.getString("clock"))
        assertEquals(47.346, result.getDouble("confirmedMs"), 0.001)

        report.put("input", JSONObject().put("source", "APP_SCRIPTED_HANDLER"))
        assertTrue(A7PhoneEvidence.summarize(report).isNull("confirmedMs"))
    }

    @Test fun motionAndProgrammeContinuityAreSeparateVerdicts() {
        fun callbacks(bytes:Long) : JSONObject {
            val sink=JSONObject().put("acceptedBytes",bytes)
            for (field in listOf("pauses","flushes","discontinuities","regressions","pcmGapsOver20ms"))
                sink.put(field,0)
            val endpoint=JSONObject().put("id",1).put("playing",true).put("videoEvents",1)
                .put("audioTrackEvents",1).put("audioUnderruns",0).put("audioSinkErrors",0).put("sink",sink)
            return JSONObject().put("activeVideoDecoders",1).put("video",endpoint)
                .put("programme",endpoint).put("audible",true)
        }
        val after=callbacks(200)
        val report=JSONObject().put("outputCallbacksBefore",callbacks(100)).put("outputCallbacksAfter",after)
            .put("longestObservedEglGapWithinInteractionMs",80)
        assertTrue(A7PhoneEvidence.summarize(report).getBoolean("continuityObserved"))
        report.put("longestObservedEglGapWithinInteractionMs",108)
        assertFalse(A7PhoneEvidence.summarize(report).getBoolean("continuityObserved"))
        report.put("longestObservedEglGapWithinInteractionMs",80)
        after.getJSONObject("programme").put("audioUnderruns",1)
        assertFalse(A7PhoneEvidence.summarize(report).getBoolean("continuityObserved"))
    }

    @Test fun slotsRespectProgrammeHeadroomAndVisibleLimit() {
        fun slots(ms: Long, visible: Int = 1, stable: Boolean = true, pressure: Boolean = false) =
            A7PreviewPool.slots(8, visible, ms, stable, pressure)
        assertEquals(0, slots(11_999))
        assertEquals(2, slots(12_000))
        assertEquals(4, slots(24_000))
        assertEquals(1, slots(24_000, visible = 9))
        assertEquals(0, slots(24_000, visible = 10))
        assertEquals(0, slots(24_000, stable = false))
        assertEquals(0, slots(24_000, pressure = true))
        assertEquals(3, A7PreviewPool.slots(3, 1, 24_000, true, false))
    }

    @Test fun onlyRequestedPoolMembersArePromotable() {
        val pool = listOf(1, 2, 3, 4)
        assertTrue(A7PreviewPool.covers(pool, listOf(3)))
        assertTrue(A7PreviewPool.covers(pool, listOf(2, 1)))
        assertFalse(A7PreviewPool.covers(pool, listOf(2, 5)))
        assertFalse(A7PreviewPool.covers(pool, listOf(4, 4)))
        assertFalse(A7PreviewPool.covers(pool, emptyList()))
        assertEquals(3_350L, A7PreviewPool.horizonMs(0L))
        assertEquals(4_150L, A7PreviewPool.horizonMs(1300L))
        assertEquals(5_000L, A7PreviewPool.horizonMs(Long.MAX_VALUE))
    }

    @Test fun forecastOrderWinsAndIdleSlotsKeepChanging() {
        val catalogue = listOf("5", "10", "12", "6", "87", "44")
        val favourites = setOf("5", "10")
        assertEquals(listOf("6", "12", "5", "10"), A7PreviewPool.rankedChannels(catalogue,
            listOf("6", "12"), favourites, 0) { it }.take(4))
        assertEquals(listOf("5", "10"), A7PreviewPool.rankedChannels(catalogue, emptyList(), favourites, 0) { it }.take(2))
        assertEquals(listOf("5", "87"), A7PreviewPool.rankedChannels(catalogue, emptyList(), favourites, 4) { it }.take(2))
        assertEquals(listOf("12", "6"), A7PreviewPool.rankedChannels(catalogue, emptyList(), emptySet(), 2) { it }.take(2))
    }

    @Test fun suffixRequiresExactIdentityAndOneStrongValidator() {
        val base = mapOf("Content-Length" to listOf("123"), "etag" to listOf("\"v1\""))
        assertEquals("\"v1\"", PlanRRangeReader.suffixIdentity(base, 123, 200))
        assertNull(PlanRRangeReader.suffixIdentity(base, 124, 200))
        assertNull(PlanRRangeReader.suffixIdentity(base, 123, 206))
        for ((key, value) in listOf("ETag" to "\"duplicate\"", "etag" to "W/\"v1\"",
            "Accept-Ranges" to "none", "Content-Encoding" to "gzip", "Content-Range" to "bytes 0-122/123"))
            assertNull(PlanRRangeReader.suffixIdentity(base + (key to listOf(value)), 123, 200))
    }

    @Test fun lateChoiceStillNeedsPreparedEpochAndAnUnreadParent() {
        val spec = ArchiveVideoSplice.Spec("next", 1, 1_300_000L, 2_000_000L, setOf(0),
            adaptive = true, progressiveEpoch = 1L, lateProgressive = true)
        assertTrue(ArchiveCameraChange.canArmAt(spec, 1000, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(spec.copy(lateProgressive = false), 1000, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(spec.copy(progressiveEpoch = null), 1000, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(spec, 1075, 1f))
        val clock = ArchiveStartupClock(1000, 1f, true, true, programmeBufferMs = 12_000,
            rendererReadUs = 1_220_000, queuedParentsUs = listOf(spec.startUs))
        assertTrue(progressiveMovingParentEligible(clock, spec.startUs, spec.endUs, true))
        assertFalse(progressiveMovingParentEligible(clock, spec.startUs, spec.endUs))
        assertFalse(progressiveMovingParentEligible(clock.copy(rendererReadUs = 1_240_000), spec.startUs, spec.endUs, true))
        assertFalse(progressiveMovingParentEligible(clock.copy(advancing = false), spec.startUs, spec.endUs, true))
    }

    @Test fun readAheadStopsDeferringWhenReserveFallsOrPlaybackResets() {
        val gate = ArchiveCameraReadAhead()
        fun tick(time: Long) {
            gate.output(time)
            gate.begin(time, time, 2000, true, 1_220_000, 1_300_000, true)
        }
        tick(980_000)
        assertFalse(gate.deferInput())
        tick(1_000_000)
        assertTrue(gate.deferInput())
        assertTrue(gate.deferInput())
        assertEquals(1L, gate.lateRenders)
        tick(1_076_000)
        assertFalse(gate.deferInput())
        gate.reset()
        assertFalse(gate.deferInput())
    }

    @Test fun evidenceCountsApplyTimeAndDoesNotTreatReplacementAsContinuity() {
        fun endpoint(id: Long, events: Long) = JSONObject().put("id", id)
            .put("videoEvents", events).put("audioUnderruns", events)
        val start = JSONObject().put("video", endpoint(1, 4)).put("programme", endpoint(2, 3))
        val end = JSONObject().put("video", endpoint(1, 6)).put("programme", endpoint(3, 3))
        val report = JSONObject().put("outputCallbacksBefore",start).put("outputCallbacksAfter",end)
            .put("outcome","MOVING_REQUESTED_ATLAS").put("hasMovingRequestedEglEdge", true)
            .put("eglMotionEvidence","MATCHED_ATLAS_MOTION")
            .put("switchTiming", JSONObject().put("pickerActivation", JSONObject().put("applyToTraceMs", 10)))
        assertTrue(A7PhoneEvidence.summarize(report).isNull("under700"))
        val evidence = A7PhoneEvidence.summarize(report.put("confirmedMovingRequestedAtlasEglMs", 690))
        assertFalse(evidence.getBoolean("under700"))
        assertTrue(evidence.getBoolean("under1000"))
        assertEquals(700.0, evidence.getDouble("confirmedMs"), 0.0)
        assertEquals(2L, evidence.getLong("videoDecoderEvents"))
        assertFalse(evidence.getBoolean("sameProgramme"))
        assertTrue(evidence.isNull("audioUnderruns"))
        assertTrue(A7PhoneEvidence.summarize(report.put("confirmedMovingRequestedAtlasEglMs", 689)).getBoolean("under700"))
        assertTrue(A7PhoneEvidence.summarize(report.put("outcome","SUPERSEDED")).isNull("confirmedMs"))
    }
}
