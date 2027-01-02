package app.grandvisor.tiled

import app.grandvisor.LayoutMode
import app.grandvisor.allowsArchiveCameraEdit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ArchiveCameraChangeTest {
    @Test fun queuedReplacementRequiresACompleteContiguousPredecessor() {
        assertTrue(ArchiveCameraChange.retainsQueuePrefix(true, 1_920_000L, 1_920_000L, 7, 7))
        assertFalse(ArchiveCameraChange.retainsQueuePrefix(false, 1_920_000L, 1_920_000L, 7, 7))
        assertFalse(ArchiveCameraChange.retainsQueuePrefix(true, 1_900_000L, 1_920_000L, 7, 7))
        assertFalse(ArchiveCameraChange.retainsQueuePrefix(true, 1_940_000L, 1_920_000L, 7, 7))
        assertFalse(ArchiveCameraChange.retainsQueuePrefix(true, 1_920_000L, 1_920_000L, 6, 7))
    }

    @Test fun comparableOriginRescuesOnlyWhileTwoReadsFitAndProgrammeHasPriority() {
        fun rescue(cost:Long?=200L,available:Long=350L,reserve:Long=5600L,
                   workers:Int=1,busy:Int=0,room:Boolean=true,speed:Float=1f) =
            ArchiveCameraChange.comparableReadMs(cost,available,900L,reserve,workers,busy,room,speed)
        assertEquals(350L,rescue())
        assertNull(rescue(cost=null))
        assertNull(rescue(cost=201))
        assertNull(rescue(available=349))
        assertNull(rescue(reserve=5599))
        assertNull(rescue(workers=0))
        assertNull(rescue(busy=1))
        assertNull(rescue(room=false))
        assertNull(rescue(speed=2f))
    }

    @Test fun f1LayoutsAllowAdaptiveArchiveEdits() {
        for (layout in LayoutMode.entries.filter { it.isF1Style }) {
            assertTrue(layout.name, layout.allowsArchiveCameraEdit(adaptive = true))
            assertFalse(layout.name, layout.allowsArchiveCameraEdit(adaptive = false))
        }
        assertTrue(LayoutMode.TV.allowsArchiveCameraEdit(adaptive = false, reserved = true))
        assertFalse(LayoutMode.CUSTOM.allowsArchiveCameraEdit(adaptive = true))
        assertFalse(LayoutMode.SINGLE_DECODER_TEST.allowsArchiveCameraEdit(adaptive = true))
    }

    @Test fun renditionChangeKeepsTheProgrammeWithAnUnchangedCameraList() {
        val programme = listOf("main")
        assertEquals(setOf(0), ArchiveCameraChange.retainedSelection(programme, programme, "main", true, true))
        assertNull(ArchiveCameraChange.retainedSelection(programme, programme, "main", true, false))
        assertNull(ArchiveCameraChange.retainedSelection(programme, programme, "main", false, true))
        assertNull(ArchiveCameraChange.retainedSelection(programme, listOf("onboard"), "main", true, true))
        assertEquals(setOf(0), ArchiveCameraChange.retainedSelection(programme, listOf("main", "onboard"), "main", true, false))
    }

    @Test fun stopsUnclaimedPreparationDuringSustainedProgrammeRebuffer() = runBlocking {
        var now = 0L
        var workerRetired = false
        val result = runCatching {
            ArchiveCameraChange.preflightWithProgrammePriority<AutoCloseable>(
                rebuffering = { true },
                nowMs = { now.also { now += app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS } },
            ) { try { awaitCancellation() } finally { workerRetired = true } }
        }
        assertTrue(result.exceptionOrNull() is ArchiveCameraChange.ProgrammePreflightStalled)
        assertTrue(workerRetired)
    }

    @Test fun aBriefRebufferDoesNotDiscardPreparedCamera() = runBlocking {
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        var samples = 0
        val candidate = AutoCloseable { error("The successful caller owns the candidate") }
        val result = ArchiveCameraChange.preflightWithProgrammePriority(
            rebuffering = { (++samples).also { if (it == 3) ready.complete(Unit) } != 2 },
            nowMs = { samples * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong() },
        ) { ready.await(); candidate }
        assertSame(candidate, result)
    }

    @Test fun slightlyLateIncumbentEstimateDoesNotSkipAOneMissingLaneProbe() {
        fun probe(reserveMs: Long, reads: Int, missing: Int = 1, queued: Boolean = true) =
            ArchiveCameraChange.canProbeSingleMissingInput(2_342, 2_499, reserveMs, 1f, missing, reads, queued)

        // Build 132 trace 15 had two exact lanes and only one missing camera.
        assertTrue(probe(10_379, 0))
        assertFalse(probe(8_500, 0))
        assertFalse(probe(10_379, 1))
        assertFalse(probe(10_379, 0, missing = 2))
        assertFalse(probe(10_379, 0, queued = false))
    }

    @Test fun build219ColdAddDoesNotSkipUnreadCutBasedOnOneForecast() {
        fun probe(reserveMs: Long = 8_756, busyReads: Int = 0, queued: Boolean = true,
                  missing: Int = 1) = ArchiveCameraChange.canProbeSingleMissingInput(
            availableMs = 727, forecastMs = 1_108, reserveMs = reserveMs, speed = 1f,
            missing = missing, programmeReads = busyReads, hasQueuedCut = queued)
        assertTrue(probe())
        assertFalse(probe(reserveMs = 5_834))
        assertFalse(probe(busyReads = 1))
        assertFalse(probe(queued = false))
        assertFalse(probe(missing = 2))
    }

    @Test fun aShortQueuedCutStillGetsOneProbeWithProgrammeReserve() {
        fun probe(remainingMs: Long = 214, forecastMs: Long = 330, programmeReads: Int = 0,
                  reserveMs: Long = 12_000, queued: Boolean = true) =
            ArchiveCameraChange.canProbeSingleMissingInput(remainingMs, forecastMs, reserveMs,
                1f, 1, programmeReads, queued)
        assertTrue(probe())
        assertFalse(probe(remainingMs = 149))
        assertFalse(probe(forecastMs = 700))
        assertFalse(probe(programmeReads = 1))
        assertFalse(probe(reserveMs = 4_000))
        assertFalse(probe(queued = false))
    }

    @Test fun anUnreadCutWithTwoMissingLanesCanUseTheRemainingRunway() {
        // #156 Alonso had 342 ms after deducting the renderer lead.
        fun probe(queued: Boolean = true, workers: Int = 4, busy: Int = 0, reserveMs: Long = 16_000) =
            ArchiveCameraChange.canProbePartlyCachedCut(342, 624, reserveMs, 1f, 5, 3, workers, busy, queued)
        assertTrue(probe())
        assertFalse(probe(queued = false))
        assertFalse(probe(workers = 1))
        assertFalse(probe(busy = 1))
        assertFalse(probe(reserveMs = 8_000))
    }
    @Test fun reachedFirstGopStillProvesTheNextCutWhileTheOldTailIsLoading() {
        val group = 331L
        val firstGopEnd = 1_908_480_000L
        fun match(complete: Boolean = true, prefixLast: Boolean = false,
                  nextGroup: Long = group, nextStart: Long = firstGopEnd) =
            ArchiveCameraChange.completedContinuation(group, firstGopEnd, complete,
                prefixLast, nextGroup, nextStart)
        assertTrue(match())
        assertFalse(match(complete = false))
        assertFalse(match(prefixLast = true))
        assertFalse(match(nextGroup = group + 1))
        assertFalse(match(nextStart = firstGopEnd + 20_000L))
    }

    @Test fun ownedParentDoesNotWaitForAnInternalCutWhenItsFirstIdrIsStillUnread() {
        val parent = 1_918_080_000L // A4_ADD_14's parent, before its later measured cut.
        val end = parent + 5_760_000L
        fun retained(clock: Long, renderer: Long, parentQueued: Boolean = true, speed: Float = 1f) =
            ArchiveCameraChange.retainedCut(clock, speed, renderer, parent, end,
                if (parentQueued) listOf(parent) else emptyList(), listOf(parent + 1_920_000L), emptyList())
        assertEquals(ArchiveCameraChange.RetainedCut(parent, internal = false, shortLead = false),
            retained(parent - 500_000, parent - 180_000))
        assertEquals(ArchiveCameraChange.RetainedCut(parent, internal = false, shortLead = true),
            retained(parent - 280_000, parent - 100_000))
        assertNull(retained(parent - 225_000, parent - 100_000))
        // At 0.75× the ordinary 350 ms wall-time lead is 262.5 ms of media.
        assertNull(retained(parent - 250_000, parent - 100_000, speed = 0.75f))
        assertNull(retained(parent - 500_000, parent - 60_000))
        assertNull(retained(parent - 500_000, -1L))
        assertNull(retained(parent - 500_000, parent - 100_000, parentQueued = false)) // Unproved internal GOP.
    }

    @Test fun build172RetainedPlanKeepsTheNextVerifiedCutIfTheFirstPasses() {
        val start = 1_918_080_000L
        val first = start + 1_920_000L
        val next = first + 1_920_000L
        val end = next + 1_920_000L
        val observed = listOf(next, first, first, first + 10_000, end)
        fun plan(position: Long, watermark: Long, proof: Set<Long> = setOf(first, next)) =
            ArchiveCameraChange.retainedPlan(position,1f,watermark,start,end,listOf(start),observed,proof::contains)
        for ((lead, arm) in listOf(754L to 678L,448L to 407L,499L to 507L)) {
            val position = first - lead * 1000L
            val initial = requireNotNull(plan(position,position + 300_000L))
            assertEquals(first,initial.normal.positionUs)
            assertEquals(next,initial.following?.positionUs)
            val actual = position + arm * 1000L
            val remaining = requireNotNull(plan(actual, actual + 300_000L))
            assertEquals(next,remaining.normal.positionUs)
            assertNull(remaining.following)
            assertNull(plan(actual,actual + 300_000L, setOf(first)))
        }
        assertEquals(first,plan(first - 225_001L,first - 60_001L)?.normal?.positionUs)
        assertEquals(next,plan(first - 225_000L,first - 60_001L)?.normal?.positionUs)
        assertEquals(next,plan(first - 225_001L,first - 60_000L)?.normal?.positionUs)
        assertEquals(start,plan(start - 300_000L,start - 100_000L)?.normal?.positionUs)
        assertEquals(first,plan(start - 300_000L,start - 100_000L)?.following?.positionUs)
    }

    @Test fun mostlyResidentBuild70CutGetsOneIdleLaneProbe() {
        fun probe(reads: Int, reserve: Long, hits: Int) =
            ArchiveCameraChange.canProbePartlyCachedCut(512L, 794L, reserve, 1f, 5, hits, 4, reads)
        assertTrue(probe(0, 15_000L, 3))
        assertFalse(probe(1, 15_000L, 3))
        assertFalse(probe(0, 5_000L, 3))
        assertFalse(probe(0, 15_000L, 2))
    }

    @Test fun wideExpansionSpendsOnlyIdleWorkersAndProtectsProgrammeReads() {
        fun slots(remaining: Int, reserve: Long = 17_200L, busy: Int = 0, thermal: Int = 0) =
            ArchiveCameraChange.overlapSlots(4, remaining, 4, reserve, busy, thermal)
        assertEquals(listOf(0, 0, 1, 2, 2, 2), (5 downTo 0).map { slots(it) })
        assertEquals(0, slots(1, busy = 1))
        assertEquals(0, slots(2, thermal = 3))
        assertEquals(0, slots(2, reserve = 11_999L))
        assertEquals(1, ArchiveCameraChange.overlapSlots(4, 2, 1, 16_000L, 0, 1))
        assertEquals(0, ArchiveCameraChange.overlapSlots(4, 2, 1, 16_000L, 1, 1))
        fun tryEarlier(workers: Int = 4, reads: Int = 0, available: Long = 2044L, hits: Int = 4) =
            ArchiveCameraChange.canProbePartlyCachedCut(available, 2639, 17_200, 1f, 8, hits, workers, reads)
        assertTrue(tryEarlier())
        assertFalse(tryEarlier(workers = 3))
        assertFalse(tryEarlier(reads = 1))
        assertFalse(tryEarlier(available = 1700L))
        assertFalse(tryEarlier(hits = 3))
    }

    @Test fun televisionRejectsPadded720AndRepacksThree540FeedsForFullHd() {
        fun hd(w:Int,h:Int) = w<=1920 && h<=1088
        assertNull(HevcArchiveAtlasPlan.televisionWidth(3,1920,1088,32,4096,::hd))
        val width = requireNotNull(HevcArchiveAtlasPlan.televisionWidth(3,960,544,32,4096,::hd))
        assertEquals(HevcArchiveAtlasPlan(2,2),HevcArchiveAtlasPlan.chooseUniform(3,960,544,32,width,2176))
        assertEquals(4096,HevcArchiveAtlasPlan.televisionWidth(3,1920,1088,32,4096) { w,h ->
            w==3840 && h==2176 })
        assertNull(HevcArchiveAtlasPlan.televisionWidth(3,960,544,32,4096) { _,_->false })
    }


    @Test fun onlyHealthySameOwnerMayWaitForResume() {
        assertTrue(ArchiveCameraChange.awaitResume(true,true,false,false,2499))
        assertFalse(ArchiveCameraChange.awaitResume(true,true,false,false,2500))
        assertFalse(ArchiveCameraChange.awaitResume(false,true,false,false,1))
        assertFalse(ArchiveCameraChange.awaitResume(true,false,false,false,1))
        assertFalse(ArchiveCameraChange.awaitResume(true,true,true,false,1))
    }

    @Test fun build30PauseBeforeClaimedCutDoesNotConsumePlaybackBudget() {
        val timer = ArchiveCameraChange.SubmissionBudget(0,8000)
        fun sample(at:Long,paused:Boolean,ready:Boolean=true,pos:Long=2_831_197L) =
            timer.sample(at,paused,ready,pos,2_832_000_000L)
        assertEquals(6300L,sample(1700,true))
        assertEquals(6300L,sample(10000,true))
        assertEquals(6300L,sample(14000,false))
        assertEquals(5497L,sample(14803,false))
        assertEquals(0L,sample(20300,false))
    }

    @Test fun build30BufferingAndStalledOutputStillTimeOut() {
        for ((ready,position) in listOf(false to 2831197L,true to 2832000L)) {
            val timer = ArchiveCameraChange.SubmissionBudget(0,8000)
            timer.sample(100,true,ready,position,2832000000L)
            assertEquals(0L,timer.sample(8000,true,ready,position,2832000000L))
        }
    }

    @Test fun build29Trace7DistinguishesLostLeadFromUnverifiedStarts() {
        val cuts = listOf(1_430_400_000L,1_432_320_000L)
        val intent = ArchiveCameraChange.boundaryEvidence(1_429_283_000L,1f,1_429_860_000L,
            cuts,1_434_240_000L,1_434_240_000L)
        assertEquals(cuts.first(),intent.firstUnreadUs)
        assertEquals("INCOMING_PROOF_REQUIRED",intent.reason)
        val handoff = ArchiveCameraChange.boundaryEvidence(1_430_166_000L,1f,1_430_700_000L,
            cuts,1_434_240_000L,1_434_240_000L,cuts.last())
        assertEquals(cuts.first(),handoff.nextStartUs)
        assertEquals(cuts.last(),handoff.firstUnreadUs)
        assertEquals("RENDERER_FENCE",handoff.reason)
        val missed = ArchiveCameraChange.boundaryEvidence(1_429_283_000L,1f,1_429_860_000L,
            cuts,1_434_240_000L,1_434_240_000L,cuts.last())
        assertEquals("EARLIER_UNVERIFIED",missed.reason)
        val timing=app.grandvisor.A4SwitchTiming(0L) { 1L }
        timing.boundary("INTENT",1_429_283_000L,1_429_860_000L,intent,1117.0,null)
        timing.boundary("HANDOFF",1_430_166_000L,1_430_700_000L,handoff,2154.0,cuts.last())
        val rows=timing.snapshot().getJSONArray("boundaries")
        assertTrue(rows.getJSONObject(0).isNull("selectedUs"))
        assertEquals("RENDERER_FENCE",rows.getJSONObject(1).getString("reason"))
        assertEquals(2154.0,rows.getJSONObject(1).getDouble("minimumWaitMs"),0.0)
    }

    @Test fun coldProgrammeCanOverlapOneUnambiguousAudioPlaylistAtOneVideoWorker() {
        fun audio(vararg variants: String?, competing: Int = 0, thermal: Int = 0) =
            ArchiveCameraChange.commonStartupAudio(variants.toList(),competing,thermal) { it }
        assertEquals("en",audio("en"))
        assertEquals("en",audio("en","en","en"))
        assertNull(audio("en","fr"))
        assertNull(audio(null,"en"))
        assertNull(audio("en",null))
        assertNull(audio("en",competing=1))
        assertNull(audio("en",thermal=3))
        assertNull(audio())
    }

    @Test fun newlyResidentProbeStillRequiresReserveAndFreshRendererEvidence() {
        fun can(read:Long=1_429_860_000L,buffer:Long=8_000L,feeds:Int=4,speed:Float=1f) =
            ArchiveCameraChange.earlierLocalProofAllowed(1_430_400_000L,1_429_283L,read,speed,buffer,feeds)
        assertTrue(can())
        assertFalse(can(read=-1L))
        assertFalse(can(buffer=7999))
        assertFalse(can(read=1_430_000_000L))
        assertFalse(can(speed=2f))
        assertTrue(can(buffer=4000,feeds=1))
        assertFalse(can(buffer=3999,feeds=1))
        for (count in 9..10) {
            assertFalse(can(buffer=11999,feeds=count))
            assertTrue(can(buffer=12000,feeds=count))
            assertFalse(can(buffer=12000,feeds=count,read=1_430_000_000L))
        }
        assertFalse(can(buffer=20000,feeds=11))
    }

    @Test fun earlierCacheOnlyProbeMustReproveOrUsePreparedFallback() = runBlocking<Unit> {
        val local=group(248).copy(startUs=1_430_400_000L,internalCut=true)
        val fallback=group(249)
        for (outcome in listOf("MATCH","EVICTED","MISMATCH","DISCARDED")) {
            var verified=false
            val loads=mutableListOf<Int>()
            val result=ArchiveCameraChange.prepare(
                initialGroup=249, discardedGroup=248.takeIf { outcome=="DISCARDED" },
                firstLocalCut={ floor ->
                    assertEquals(if (outcome=="DISCARDED") 249 else 248,floor)
                    local
                },
                next={ if (verified && it<=248) local else fallback },
                speed=1f, current={}, positionMs={1_429_283L},
                load={ spec ->
                    loads += spec.group
                    verified=spec===local && outcome=="MATCH"
                    spec===fallback || outcome!="EVICTED"
                }
            ) { _,_,_ -> }
            when (outcome) {
                "MATCH" -> { assertEquals(listOf(248),loads); assertEquals(local,result) }
                "DISCARDED" -> { assertEquals(listOf(249),loads); assertEquals(fallback,result) }
                else -> { assertEquals(listOf(248,249),loads); assertEquals(fallback,result) }
            }
        }
    }

    @Test fun skippedParentCanUseOneLocalProofWithoutAnyInternalCuts() = runBlocking<Unit> {
        val parent = group(248)
        val fallback = group(249)
        val position = parent.startUs / 1000 - 1200L
        // A cold forecast selected the successor before the picker inputs arrived.
        val prepared = ArchiveCameraChange.prepare(
            next = { if (it <= parent.group) parent else fallback },
            speed = 1f, current = {}, positionMs = { position },
            startupMediaPreparation = true, initialForecast = { ArchiveCameraChange.ProbeForecast.TRY_LATER },
            load = { it == fallback },
        ) { _, _, _ -> }
        assertEquals(fallback, prepared)
        for (outcome in listOf("READY", "EVICTED", "MOVED", "DISCARDED", "SHORT_MARGIN")) {
            val loads = mutableListOf<Int>()
            var probes = 0
            val result = ArchiveCameraChange.prepare(
                initialGroup = requireNotNull(prepared).group,
                discardedGroup = parent.group.takeIf { outcome == "DISCARDED" },
                firstLocalCut = {
                    probes++
                    parent.copy(pinnedParent = outcome == "SHORT_MARGIN")
                },
                next = { floor ->
                    if (floor <= parent.group && outcome != "MOVED") parent else fallback
                },
                speed = 1f, current = {}, positionMs = { position },
                load = {
                    loads += it.group
                    it == fallback || outcome != "EVICTED"
                },
            ) { _, _, _ -> }
            assertEquals(1, probes)
            assertEquals(if (outcome == "READY") parent else fallback, result)
            assertEquals(when (outcome) {
                "READY" -> listOf(248)
                "DISCARDED", "SHORT_MARGIN" -> listOf(249)
                else -> listOf(248, 249)
            }, loads)
        }
    }

    @Test fun localPredecessorCanFinishAtItsExactUnreadStartWithoutALaterCut() = runBlocking<Unit> {
        val prior = group(248)
        val fallback = group(249)
        val position = prior.startUs / 1_000L - 1_200L
        for (scenario in listOf("UNREAD", "CONSUMED", "RESERVED", "REMOVED")) {
            val observedStart = CompletableDeferred<Unit>()
            val loads = mutableListOf<Int>()
            val outcomes = mutableListOf<String>()
            var proved = false
            val result = ArchiveCameraChange.prepare(
                next = { floor -> if (proved && floor <= prior.group) prior else fallback },
                speed = 1f, current = {}, initialGroup = fallback.group, positionMs = { position },
                firstLocalCut = { prior },
                localStartQueued = { spec ->
                    ArchiveCameraChange.queuedLocalStart(spec, position, speed = 1f,
                        readUs = if (scenario == "CONSUMED") prior.startUs else prior.startUs - 200_000L,
                        reservedThroughUs = if (scenario == "RESERVED") prior.startUs else -1L,
                        starts = if (scenario == "REMOVED") emptyList() else listOf(prior.startUs)).also {
                        if (it) observedStart.complete(Unit)
                    }
                },
                load = { spec ->
                    loads.add(spec.group)
                    if (spec == prior) {
                        observedStart.await()
                        proved = true
                    }
                    true
                },
            ) { outcome, _, _ -> outcomes.add(outcome) }
            if (scenario == "UNREAD") {
                assertEquals(prior, result)
                assertEquals(listOf(prior.group), loads)
                assertEquals(listOf("READY"), outcomes)
            } else {
                assertEquals(fallback, result)
                assertEquals(listOf(prior.group, fallback.group), loads)
                assertEquals(listOf("BOUNDARY_MOVED", "READY"), outcomes)
            }
        }
    }

    @Test fun retirementCanUseMeasuredSingleReadWithoutSkippingReachableParent() = runBlocking<Unit> {
        val clock=ArchiveStartupClock(0L,1f,true,true,programmeBufferMs=6000,recentReadMs=300,
            incumbentLabels=setOf("F1","LEC","NOR"))
        fun runway(sample:ArchiveStartupClock=clock,label:String?="F1") =
            ArchiveCameraChange.probeRunwayMs(1,sample,label)
        assertEquals(550L,runway())
        assertEquals(3000L,runway(label="VER"))
        assertEquals(3000L,runway(label=null))
        assertEquals(3000L,runway(clock.copy(programmeBufferMs=5999)))
        assertEquals(3000L,runway(clock.copy(recentReadMs=0)))
        assertEquals(3000L,runway(clock.copy(advancing=false)))
        val near = group(249)
        val far = group(250)
        val result = ArchiveCameraChange.prepare(
            next = { if (it<=249) near else far },speed=1f,current={},positionMs={near.startUs/1000-1200L},
            load={true},probeMs=runway(),startupMediaPreparation=true
        ) { _,_,_ -> }
        assertEquals(near,result)
    }

    @Test fun build25SkipsOnlyUnreachableColdParentsAndKeepsCachedCuts() = runBlocking<Unit> {
        for (id in listOf(222,275)) for (cached in listOf(false,true)) {
            val loaded = mutableListOf<Int>()
            val target = group(id)
            val position = target.startUs / 1000 - 1200
            val output = ArchiveCameraChange.prepare(
                next = { minimum -> group(maxOf(id,minimum)) },
                speed = 1f, current = {}, positionMs = { position },
                startupMediaPreparation = true, laterCutQueued = { true },
                initialForecast = {
                    if (ArchiveCameraChange.forecastMs(4, 3, 4, 1500) > 850) ArchiveCameraChange.ProbeForecast.TRY_LATER
                    else ArchiveCameraChange.ProbeForecast.DEFAULT
                },
                inputsReady = { cached },
                load = { loaded += it.group; true }
            ) { _,_,_ -> }
            assertEquals(listOf(if (cached) id else id+1), loaded)
            assertEquals(loaded.single(),output?.group)
        }
    }

    @Test fun build49ProbeTriesPartlyCachedCutWithinOneWave() = runBlocking<Unit> {
        fun allowed(reserve: Long = 15_000, forecastMs: Long = 972, hits: Int = 3,
                    workers: Int = 4, programmeReads: Int = 0) =
            ArchiveCameraChange.canProbePartlyCachedCut(759, forecastMs, reserve, 1f, 5, hits, workers, programmeReads)
        assertTrue(allowed())
        assertFalse(allowed(reserve = 11_999))
        assertFalse(allowed(forecastMs = 1_100))
        assertFalse(allowed(hits = 2))
        assertFalse(allowed(workers = 1))
        assertFalse(allowed(programmeReads = 2))

        val early = group(540).let { it.copy(startUs = it.endUs - 1_920_000, internalCut = true) }
        val later = group(541)
        val loaded = mutableListOf<Int>()
        var position = early.startUs / 1000 - 1_109L
        val result = ArchiveCameraChange.prepare(
            next = { minimum -> if (minimum <= early.group && position < early.startUs / 1000 - 350) early else later },
            speed = 1f, current = {}, positionMs = { position }, startupMediaPreparation = true,
            initialForecast = { ArchiveCameraChange.ProbeForecast.TRY_CURRENT },
            coldCutTooClose = { true },
            load = {
                loaded += it.group
                position += 700
                true
            }
        ) { _, _, _ -> }
        assertEquals(listOf(540), loaded)
        assertEquals(early, result)
    }

    @Test fun longQueueKeepsGroup438FirstInternalIdrEvenWithFiftySecondsBuffered() {
        val first=2522880000L
        val queue=List(27) { index -> first+index*1920000L }
        fun internal(time:Long)=time.takeIf { (time-first)%5760000L!=0L }
        val cuts=ArchiveCameraChange.completedCuts(queue,::internal)
        val earliest=2522896000L+ArchiveCameraChange.queueLeadUs(1f)
        assertEquals(2524800000L,cuts.first { it>earliest })
        assertTrue(cuts.first() !in queue.takeLast(24))
        assertEquals(18,cuts.size)
        assertFalse(cuts.contains(first))
        assertTrue(ArchiveCameraChange.completedCuts(listOf(first+1920000L),::internal).isEmpty())
        val timing=app.grandvisor.A4SwitchTiming(0L){1L}
        timing.armed(438,cuts.first(),true,2522896L,1f,cuts+List(24){2600000000L+it*1920000L})
        val arm=timing.snapshot().getJSONArray("arms").getJSONObject(0)
        assertEquals(42,arm.getInt("queuedCutCount"))
        assertEquals(24,arm.getJSONArray("queuedCutsUs").length())
        assertEquals(cuts.first(),arm.getJSONArray("queuedCutsUs").getLong(0))
    }

    @Test fun measuredProbeOnlyAdvancesWithHealthyPlayback() = runBlocking<Unit> {
        val clock = ArchiveStartupClock(0L,1f,true,true,programmeBufferMs=25000,recentReadMs=300)
        assertEquals(550L,ArchiveCameraChange.probeRunwayMs(2,clock))
        assertEquals(800L,ArchiveCameraChange.probeRunwayMs(8,clock))
        assertEquals(1500L,ArchiveCameraChange.probeRunwayMs(2,clock.copy(recentReadMs=0)))
        assertEquals(3000L,ArchiveCameraChange.probeRunwayMs(8,clock.copy(programmeBufferMs=9000)))
        val source=Any()
        val early=ArchiveVideoSplice.Spec(source,1,1_200_000,7_200_000,setOf(0),adaptive=true)
        val later=early.copy(group=2,startUs=7_200_000,endUs=13_200_000)
        val chosen=ArchiveCameraChange.prepare(next={ if(it<=1)early else later },speed=1f,current={},
            load={true},positionMs={0L},startupMediaPreparation=true,
            probeMs=ArchiveCameraChange.probeRunwayMs(2,clock),report={_,_,_->})
        assertEquals(early,chosen)
    }

    @Test fun manualThreeFeedProbeKeeps459WithRealRunwayAndRechecksLateCompletion() = runBlocking<Unit> {
        val clock=ArchiveStartupClock(2640382L+545L,1f,true,true,programmeBufferMs=25967)
        assertFalse(ArchiveCameraChange.shortStartupProbe(3,clock.copy(programmeBufferMs=5000)))
        assertFalse(ArchiveCameraChange.shortStartupProbe(3,clock.copy(recentReadMs=1800)))
        assertFalse(ArchiveCameraChange.shortStartupProbe(4,clock))
        assertTrue(ArchiveCameraChange.shortStartupProbe(8,clock.copy(recentReadMs=800)))
        assertFalse(ArchiveCameraChange.shortStartupProbe(8,clock.copy(recentReadMs=900)))
        assertFalse(ArchiveCameraChange.shortStartupProbe(4,clock.copy(recentReadMs=800,programmeBufferMs=19000)))
        for (late in listOf(false,true)){
            var position=clock.positionMs
            val attempts=mutableListOf<Int>()
            val selected=ArchiveCameraChange.prepare(
                next={floor->group(maxOf(floor,((position+350)/5760+1).toInt()))},
                speed=1f,current={},positionMs={position},startupMediaPreparation=true,
                shortPairProbe=ArchiveCameraChange.shortStartupProbe(3,clock),
                load={attempts+=it.group;position+=if(late && it.group==459) 2800L else 370L;true}
            ){_,_,_->}
            assertEquals(459,attempts.first())
            assertTrue(ArchiveCameraChange.canArmAt(checkNotNull(selected),position,1f))
            if(late)assertTrue(selected.group>459) else assertEquals(459,selected.group)
        }
    }

    @Test fun singleIncomingFeedUsesMeasuredTransferWithoutChargingThreeCacheHits() {
        assertEquals(532L,ArchiveCameraChange.forecastMs(4,3,1,432))
        assertEquals(1300L,ArchiveCameraChange.forecastMs(4,3,1,0))
        assertEquals(532L,ArchiveCameraChange.forecastMs(4,2,2,432))
        val clock = ArchiveStartupClock(50_000L,2f,true,true,programmeBufferMs=8_000L)
        assertEquals(2,ArchiveCameraChange.cameraReadLimit(4,clock,0,0,4))
        assertEquals(1,ArchiveCameraChange.cameraReadLimit(4,clock,1,0,4))
        assertEquals(1,ArchiveCameraChange.cameraReadLimit(4,clock.copy(advancing=false),0,0,4))
    }

    @Test fun aQueuedStartIsUsefulOnlyInsideTheParentAndBeyondTheReadFence() {
        val parent = group(6)
        val first = parent.startUs + 1_920_000L
        val second = first + 1_920_000L
        val queue = listOf(parent.startUs,second,parent.endUs,first)
        assertEquals(second,ArchiveCameraChange.lastUsableCut(parent,queue,first))
        assertNull(ArchiveCameraChange.lastUsableCut(parent,queue,second-60_000L))
        assertNull(ArchiveCameraChange.lastUsableCut(parent.copy(startUs=second),queue,-1L))
    }

    @Test fun optionalProofOverlapNeverBorrowsIncumbentAudioCapacity() {
        val clock = ArchiveStartupClock(50_000L,2f,true,true,programmeBufferMs=9_000L)
        assertTrue(ArchiveCameraChange.canWarmDuringProof(clock,500,0))
        assertFalse(ArchiveCameraChange.canWarmDuringProof(clock,501,0))
        assertFalse(ArchiveCameraChange.canWarmDuringProof(clock,500,1))
        assertFalse(ArchiveCameraChange.canWarmDuringProof(clock.copy(programmeBufferMs=null),0,0))
        assertFalse(ArchiveCameraChange.canWarmDuringProof(clock.copy(advancing=false),0,0))
    }

    @Test fun programmeRetirementCanJoinTheNextReadWithoutOpeningAnother() {
        val clock = ArchiveStartupClock(2_617_820L,1f,true,true,programmeBufferMs=2_980L,
            incumbentLabels=setOf("F1","VER","HAM"))
        fun overlap(source:String?, sample:ArchiveStartupClock=clock, readers:Int=3) =
            ArchiveCameraChange.proofOverlap(sample,50,readers,source,"F1")
        assertEquals(ArchiveCameraChange.ProofOverlap.REUSE_ONLY,overlap("F1"))
        assertEquals(ArchiveCameraChange.ProofOverlap.REUSE_ONLY,
            overlap("F1",clock.copy(programmeBufferMs=12_000L),0))
        assertEquals(ArchiveCameraChange.ProofOverlap.NONE,overlap(null))
        assertEquals(ArchiveCameraChange.ProofOverlap.NONE,overlap("VER"))
        assertEquals(ArchiveCameraChange.ProofOverlap.NONE,overlap("F1",clock.copy(advancing=false)))
        assertEquals(ArchiveCameraChange.ProofOverlap.NONE,overlap("F1",clock.copy(incumbentLabels=setOf("VER","HAM"))))
        assertEquals(ArchiveCameraChange.ProofOverlap.FETCH,overlap(null,clock.copy(programmeBufferMs=7_000L),0))
    }

    @Test fun lateHandoffMayProbeLocal455ButOnlyADualProofCanArmIt() = runBlocking<Unit> {
        val near = group(455).let { it.copy(startUs=it.startUs+1_920_000L,internalCut=true) }
        val later = group(456)
        for (matches in listOf(true,false)) {
            val loads = mutableListOf<Int>()
            var verified = false
            val result = ArchiveCameraChange.prepare(
                firstLocalCut = { near },
                next = { if (verified) near else later },
                speed=1f, current={}, initialGroup=454,
                positionMs={ group(455).startUs / 1000L + 700L },
                load={ spec ->
                    loads += spec.group
                    verified = spec.group == near.group && matches
                    true
                },
            ) { _,_,_ -> }
            assertEquals(if (matches) listOf(455) else listOf(455,456),loads)
            assertEquals(if (matches) near else later,result)
        }
    }

    @Test fun group259ReclaimsCapacityAsProgrammeReadsFinish() {
        val clock=ArchiveStartupClock(1491947L,1f,true,true,programmeBufferMs=22932L)
        assertEquals(1,ArchiveCameraChange.cameraReadLimit(8,clock,0,4))
        assertEquals(3,ArchiveCameraChange.cameraReadLimit(8,clock,250,1))
        assertEquals(4,ArchiveCameraChange.cameraReadLimit(8,clock,350,0))
        assertEquals(2,ArchiveCameraChange.cameraReadLimit(2,clock,350,0))
        assertEquals(1,ArchiveCameraChange.cameraReadLimit(8,clock,20000,0))
    }

    @Test fun group259MayKeep260OnlyWithFullBackupAndProgrammeReserve() = runBlocking<Unit> {
        for ((reserve,offset,expected) in listOf(Triple(22932L,3840L,260),
            Triple(3999L,3840L,261),Triple(22932L,1920L,261))){
            var now=1492934L
            val attempts=mutableListOf<Int>()
            val result=ArchiveCameraChange.prepare(
                next={ floor -> if(attempts.isEmpty()) group(259).copy(startUs=1493760000L,internalCut=true)
                    else group(maxOf(260,floor)) },
                positionMs={now},speed=1f,current={},startupMediaPreparation=true,
                laterCutQueued={ it.group==260 },lastQueuedCutUs={it.startUs+offset*1000},
                programmeReserveMs={reserve},
                load={
                    attempts+=it.group
                    if(it.group==259){
                        now=1495396L
                        kotlinx.coroutines.awaitCancellation()
                    }
                    true
                }
            ){_,_,_->}
            assertEquals(listOf(259,expected),attempts)
            assertEquals(expected,result?.group)
        }
    }

    @Test fun startupSharesCapacityWithCurrentPlayback() {
        assertEquals(1,ArchiveCameraChange.metadataWorkers(4,3744,2))
        assertEquals(2,ArchiveCameraChange.metadataWorkers(4,6500,2))
        assertEquals(4,ArchiveCameraChange.metadataWorkers(4,-1,4))
        assertEquals(3,ArchiveCameraChange.metadataWorkers(4,12000,1))
    }

    @Test fun limitOnlyCompetingCameraRequestsDuringStarvation() {
        val clock = ArchiveStartupClock(10L,1f,true,true,programmeBufferMs=3737)
        assertEquals(2,ArchiveCameraChange.candidateWorkers(8,clock))
        assertEquals(1,ArchiveCameraChange.candidateWorkers(1,clock))
        assertEquals(8,ArchiveCameraChange.candidateWorkers(8,null))
        assertEquals(8,ArchiveCameraChange.candidateWorkers(8,clock.copy(upcomingCameraChange=false)))
        assertEquals(8,ArchiveCameraChange.candidateWorkers(8,clock.copy(programmeBufferMs=22000)))
        assertEquals(2,ArchiveCameraChange.candidateWorkers(8,clock.copy(speed=2f,programmeBufferMs=6000)))
    }

    @Test fun yieldingRequiresStarvationOrSlowTransfersWithLowReserve() {
        assertTrue(ArchiveCameraChange.yieldToProgramme(true,87,0))
        assertTrue(ArchiveCameraChange.yieldToProgramme(false,87,1900))
        assertTrue(ArchiveCameraChange.yieldToProgramme(false,87,0))
        assertFalse(ArchiveCameraChange.yieldToProgramme(false,1500,100))
        assertFalse(ArchiveCameraChange.yieldToProgramme(false,22982,1900))
    }

    @Test fun missed242UsesQueuedCutOf243BeforeSkippingTo244() = runBlocking<Unit> {
        val loads=mutableListOf<Int>()
        var now=242*5760L+2800
        val parent=group(243)
        val cut=parent.copy(startUs=parent.startUs+1920000,internalCut=true)
        val result=ArchiveCameraChange.prepare(next={ floor ->
            when {
                floor>243 -> group(floor)
                loads.isEmpty() -> group(242).copy(internalCut=true)
                loads.size==1 -> parent
                else -> cut
            }
        },speed=1f,current={},positionMs={now},startupMediaPreparation=true,
            laterCutQueued={it.group==243},lastQueuedCutUs={cut.startUs},
            load={ loads+=it.group;now+=if(loads.size==1)1904L else 1200L;true }
        ) { _,_,_ -> }
        assertEquals(listOf(242,243),loads)
        assertEquals(cut,result)
    }

    @Test fun firstProbeCanKeepDownloadingForAQueuedLaterCut() = runBlocking<Unit> {
        for (queued in listOf(true,false)) {
            val target = group(444)
            val result = ArchiveCameraChange.prepare(
                next = { target }, speed = 1f, current = {},
                positionMs = { 444 * 5760L - 4100L }, startupMediaPreparation = true,
                laterCutQueued = { queued }, load = { true }
            ) { outcome, _, budget ->
                assertEquals("READY", outcome)
                assertEquals(if (queued) 9510L else 5760L, budget)
            }
            assertEquals(target, result)
        }
    }

    @Test fun changingProgrammeRequiresAnIndependentSurvivingSourceAndExactWindow() {
        val tiles=listOf(1,2,3,4)
        fun plan(remove:Set<Int>,next:Int?) =
            ArchiveCameraChange.rollingSurvivors(tiles,remove,host=2,programme=1,successor=next)
        assertEquals(listOf(2,3,4),plan(setOf(1),3))
        assertEquals(listOf(3,4),plan(setOf(1,2),3))
        assertNull(plan(setOf(1),2))
        assertNull(plan(setOf(1),1))
        assertNull(plan(setOf(1),5))
        assertNull(plan(setOf(1),null))
        assertNull(plan(setOf(2),3))
        assertTrue(ArchiveCameraChange.sameProgrammeWindow(1000,1000,999,1000))
        assertFalse(ArchiveCameraChange.sameProgrammeWindow(null,null,999,1000))
        assertFalse(ArchiveCameraChange.sameProgrammeWindow(0,0,999,1000))
        assertFalse(ArchiveCameraChange.sameProgrammeWindow(1000,1001,999,1000))
        assertFalse(ArchiveCameraChange.sameProgrammeWindow(1000,1000,1000,1000))
        assertFalse(ArchiveCameraChange.sameProgrammeWindow(1000,1000,-1,1000))
    }

    @Test fun removingRollingHostRequiresIndependentAudioAndAnotherSilentOwner() {
        fun survivors(installed:List<Int>, retired:Set<Int>, host:Int?=2, audio:Int?=1) =
            ArchiveCameraChange.rollingSurvivors(installed,retired,host,audio)
        val all=listOf(3,1,2,4)
        assertEquals(listOf(3,1,4),survivors(all,setOf(2)))
        assertEquals(listOf(1,4),survivors(all,setOf(2,3)))
        assertNull(survivors(all,setOf(2,3,4)))
        assertNull(survivors(all,setOf(2,1)))
        assertNull(survivors(all,setOf(3)))
        assertNull(survivors(all,setOf(2,9)))
        assertNull(survivors(all,setOf(2),audio=5))
        assertNull(survivors(all,setOf(2),host=null))
        assertNull(survivors(all+1,setOf(2)))
        assertNull(survivors(listOf(1,2),setOf(2)))
        assertEquals(listOf(1,8),survivors((1..8).toList(),(2..7).toSet()))
    }

    @Test fun rollingSwitchWaitsForBothGatesAndRejectsAnotherProducer() = runBlocking<Unit> {
        val owner = Any()
        var handoff: Any? = owner
        var release: Any? = owner
        var current = true
        val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
        suspend fun waitForOwner(ms: Long = 1000) = ArchiveCameraChange.awaitTransfer(
            owner, { current }, { handoff }, { release }, revision, ms)
        val waiting = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { waitForOwner() }
        handoff = null
        revision.value++
        kotlinx.coroutines.yield()
        assertFalse(waiting.isCompleted)
        release = null
        revision.value++
        assertTrue(waiting.await())
        release = owner
        val stale = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { waitForOwner() }
        handoff = Any()
        revision.value++
        assertFalse(stale.await())
        handoff = owner
        assertFalse(waitForOwner(1L))
        handoff = null
        release = null
        current = false
        assertFalse(waitForOwner())
    }

    @Test fun cameraChangeAllowsOnlyDeliberateMuteWhenDecoderIsAbsent() {
        assertTrue(ArchiveCameraChange.programmeReady(1,false,true,1f))
        assertTrue(ArchiveCameraChange.programmeReady(1,true,false,0f))
        assertTrue(ArchiveCameraChange.programmeReady(0,true,false,0f))
        assertFalse(ArchiveCameraChange.programmeReady(0,false,false,0f))
        assertFalse(ArchiveCameraChange.programmeReady(0,true,true,0f))
        assertFalse(ArchiveCameraChange.programmeReady(0,true,false,1f))
        assertFalse(ArchiveCameraChange.programmeReady(2,true,false,0f))
        assertFalse(ArchiveCameraChange.programmeReady(-1,true,false,0f))
    }

    @Test fun submittedOutputWaitsForDecoderCallbacksOnlyOnCurrentGraph() = runBlocking<Unit> {
        var checks = 0
        check(ArchiveCameraChange.awaitDecoderReceipt({true},{++checks == 2}))
        check(checks == 2)
        check(!ArchiveCameraChange.awaitDecoderReceipt({false},{error("retired player queried")}))
        var current = true
        check(!ArchiveCameraChange.awaitDecoderReceipt({current},{current=false;false}))
        check(!ArchiveCameraChange.awaitDecoderReceipt({true},{false},1L))
    }

    @Test fun armedSpliceMustPublishBeforeTheNextSelectionCanMutateTheGraph() = runBlocking<Unit> {
        val fence = kotlinx.coroutines.CompletableDeferred<Unit>()
        var current = true
        val old = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            ArchiveCameraChange.awaitPublication(fence, { current })
        }
        val latest = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            ArchiveCameraChange.awaitPublication(fence, { true })
        }
        check(!old.isCompleted && !latest.isCompleted)
        current = false
        fence.complete(Unit)
        check(!old.await() && latest.await())
        check(!ArchiveCameraChange.awaitPublication(kotlinx.coroutines.CompletableDeferred(), { true }, 1L))
        check(ArchiveCameraChange.awaitPublication(null, { true }))
    }

    @Test fun interruptedTransferReservesRunwayUnlessNextGroupIsLocal() = runBlocking<Unit> {
        for (cached in listOf(false,true)) {
            var now = 2_547_750L
            val loads = mutableListOf<Int>()
            val result = ArchiveCameraChange.prepare(
                next = { floor ->
                    if (loads.isEmpty()) group(442).copy(startUs=2_549_760_000L,internalCut=true)
                    else group(maxOf(floor,443))
                },
                speed=1f, current={}, positionMs={now}, startupMediaPreparation=true,
                inputsReady={ cached && it == 443 },
                lastQueuedCutUs={ it.startUs + 3_840_000L },
                laterCutQueued={ it.group == 443 },
                load={
                    loads += it.group
                    if (it.group == 442) {
                        now += 1695L
                        kotlinx.coroutines.awaitCancellation()
                    }
                    true
                }
            ) { _,_,_ -> }
            val target = if (cached) 443 else 444
            assertEquals(listOf(442,target),loads)
            assertEquals(target,result?.group)
        }
    }

    private fun group(i: Int) = ArchiveVideoSplice.Spec("candidate", i, i * 5_760_000L,
        (i + 1) * 5_760_000L, setOf(0), true)

    @Test fun forwardHintNeedsRunwayAndBothIndexesMustMatchAfterTheRead() = runBlocking<Unit> {
        val parent = group(842)
        val first = parent.copy(startUs=parent.startUs + 1_920_000,internalCut=true)
        val second = first.copy(startUs=first.startUs + 1_920_000)
        val fallback = group(843)
        val cuts = listOf(first.startUs,second.startUs)
        val position = parent.startUs/1000
        val read = parent.startUs + 500_000
        fun fits(queued: List<Long> = cuts, watermark: Long = read,
                 reserve: Long = 8_000, measured: Long = 2_100) =
            ArchiveCameraChange.forwardReadFits(first,queued,watermark,position,reserve,measured,1f)
        assertTrue(fits())
        assertFalse(fits(listOf(first.startUs)))
        assertFalse(fits(watermark=first.startUs))
        assertFalse(fits(reserve=5_000))
        assertFalse(fits(measured=5_000))
        for (verified in listOf(first,second,fallback)) {
            val reads = mutableListOf<Int>()
            val result = ArchiveCameraChange.prepare(
                initialGroup=841,positionMs={position},speed=1f,current={},
                firstLocalCut={first},next={ if (reads.isEmpty()) fallback else verified },
                laterCutQueued={it == first},
                load={ reads.add(it.group); true }
            ) { _,_,_ -> }
            assertEquals(verified,result)
            assertEquals(if (verified == fallback) listOf(842,843) else listOf(842),reads)
        }
    }

    @Test fun missedBoundaryGetsItsOwnBudgetAndOnlyTheCurrentLeaseCanBeArmed() = runBlocking<Unit> {
        val reports = mutableListOf<Triple<String, Int, Long>>()
        var index = 674
        val result = ArchiveCameraChange.prepare({ group(index) }, 1f, {}, {
            if (it.group == 674) index++
            true
        }) { status, number, ms -> reports.add(Triple(status, number, ms)) }
        assertEquals(675, result?.group)
        assertEquals(listOf(Triple("BOUNDARY_MOVED", 674, 5760L), Triple("READY", 675, 5760L)), reports)
    }

    @Test fun boundedWhenMediaAdvancesOrSeekGoesBackwards() = runBlocking<Unit> {
        for (step in listOf(-1, 1)) {
            var loads = 0
            assertNull(ArchiveCameraChange.prepare({ group(680 + loads * step) }, 1f, {},
                { loads++; true }) { _, _, _ -> })
            assertEquals(if (step < 0) 1 else 2, loads)
        }
    }

    @Test fun overtakenReadIsRetiredBeforeTheNextGroupLoads() = runBlocking<Unit> {
        var index = 674
        var retired = false
        val results = mutableListOf<String>()
        val result = ArchiveCameraChange.prepare({ group(index) }, 1f, {}, { spec ->
            if (spec.group == 674) {
                index++
                try { awaitCancellation() } finally { retired = true }
            }
            assertTrue(retired)
            true
        }) { status, _, _ -> results.add(status) }
        assertEquals(675,result?.group)
        assertEquals(listOf("BOUNDARY_MOVED","READY"),results)
    }

    @Test fun cameraRemovalUsesAdjacentBoundaryWhenItStillHasTimeToQueue() = runBlocking<Unit> {
        val loads = mutableListOf<Int>()
        var earliest = 434
        val result = ArchiveCameraChange.prepare(next = { minimum -> group(maxOf(earliest, minimum)) },
            speed = 1f, current = {}, positionMs = { earliest * 5760L - 5_000L }, load = { target ->
                loads += target.group
                if (target.group == 434) earliest++
                true
            }, report = { _,_,_ -> })
        assertEquals(listOf(434,435),loads)
        assertEquals(435,result?.group)
    }

    @Test fun retryUsesLaterBoundaryWithoutLoadingTheInterveningGroup() = runBlocking<Unit> {
        val reports = mutableListOf<Triple<String, Int, Long>>()
        var earliest = 674
        val loads = mutableListOf<Int>()
        val result = ArchiveCameraChange.prepare(next = { minimum -> group(maxOf(earliest, minimum)) },
            speed = 1f, current = {}, positionMs = { earliest * 5760L - 1200L }, load = { target ->
                loads += target.group
                // The decoder itself remains live through both earlier groups.
                earliest++
                true
            }) { status, number, ms -> reports.add(Triple(status, number, ms)) }
        assertEquals(listOf(674, 676), loads)
        assertEquals(676, result?.group)
        assertEquals(listOf(Triple("BOUNDARY_MOVED", 674, 5760L), Triple("READY", 676, 6610L)), reports)
    }

    @Test fun localCameraInputsAvoidSkippingOneFullGroup() = runBlocking<Unit> {
        val position = 426 * 5_760L - 2_200L
        val result = ArchiveCameraChange.prepare(
            next = { minimum -> group(maxOf(426, minimum)) }, speed = 1f, current = {},
            positionMs = { position }, startupMediaPreparation = true,
            inputsReady = { it == 426 }, load = { true },
        ) { _, _, _ -> }
        assertEquals(426, result?.group)
        assertTrue(ArchiveCameraChange.canArmAt(result!!, position, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(result, position + 2_000L, 1f))
    }

    @Test fun startupSkipsABoundaryWithoutTimeForACompleteGroupRead() = runBlocking<Unit> {
        for (timeToBoundary in listOf(2_200L, 900L)) {
            val reports = mutableListOf<Triple<String, Int, Long>>()
            val position = 426 * 5_760L - timeToBoundary
            val result = ArchiveCameraChange.prepare(
                next = { minimum -> group(maxOf(426, minimum)) }, speed = 1f, current = {},
                positionMs = { position }, startupMediaPreparation = true,
                load = { target -> assertEquals(427, target.group); true },
            ) { status, number, budget -> reports.add(Triple(status, number, budget)) }
            assertEquals(427, result?.group)
            assertEquals(listOf(Triple("READY", 427, timeToBoundary + 5_760L - 350L)), reports)
        }
    }

    @Test fun startupRetryKeepsMoreRunwayForTheSecondColdRead() = runBlocking<Unit> {
        val loads = mutableListOf<Int>()
        var earliest = 432
        var position = earliest * 5_760L - 4_000L
        val result = ArchiveCameraChange.prepare(
            next = { minimum -> group(maxOf(earliest, minimum)) }, speed = 1f, current = {},
            positionMs = { position }, startupMediaPreparation = true,
            load = { target ->
                loads += target.group
                if (target.group == 432) {
                    earliest++
                    position = earliest * 5_760L - 5_000L
                }
                true
            }, report = { _, _, _ -> },
        )
        assertEquals(listOf(432, 434), loads)
        assertEquals(434, result?.group)
    }

    @Test fun startupCanUseTheLastBoundaryWhenThereIsNoLaterIndependentGroup() = runBlocking<Unit> {
        val result = ArchiveCameraChange.prepare(
            next = { minimum -> group(435).takeIf { minimum <= it.group } }, speed = 1f, current = {},
            positionMs = { 435 * 5_760L - 2_200L }, startupMediaPreparation = true,
            load = { target -> assertEquals(435, target.group); true }, report = { _, _, _ -> },
        )
        assertEquals(435, result?.group)
    }

    @Test fun finalHandoffStartsAtTheProvedGroupButNeverReusesItAfterTheClockPasses() = runBlocking<Unit> {
        var earliest = 674
        val loads = mutableListOf<Int>()
        suspend fun arm(discarded: Int? = null) = ArchiveCameraChange.prepare(
            next = { minimum -> group(maxOf(earliest, minimum)) }, speed = 1f, current = {},
            initialGroup = 676, discardedGroup = discarded, load = { loads.add(it.group) },
            report = { _, _, _ -> })
        assertEquals(676, arm()?.group)
        assertEquals(677, arm(discarded = 676)?.group)
        earliest = 679
        assertEquals(679, arm()?.group)
        assertEquals(listOf(676, 677, 679), loads)
    }

    @Test fun rearmCannotRestartAnExpiredBudgetOrRefetchTheDiscardedGroup() = runBlocking<Unit> {
        assertEquals(0L,ArchiveCameraChange.rearmBudgetMs(10_000,9_650))
        assertEquals(0L,ArchiveCameraChange.rearmBudgetMs(10_000,10_001))
        assertEquals(500L,ArchiveCameraChange.rearmBudgetMs(10_000,9_150))
        assertEquals(6_000L,ArchiveCameraChange.rearmBudgetMs(10_000,0))
        var loads = 0
        assertNull(ArchiveCameraChange.prepare({ group(680) },1f,{}, { loads++;true },680) { _,_,_ -> })
        assertEquals(0,loads)
        assertNull(ArchiveCameraChange.prepare({ group(681+loads) },1f,{}, { loads++;true },680) { _,_,_ -> })
        assertEquals(1,loads)
        assertEquals(682,ArchiveCameraChange.prepare({ group(682) },1f,{}, { true },680) { _,_,_ -> }?.group)
    }

    @Test fun failedLeaseAndCancellationCannotCommit() = runBlocking<Unit> {
        assertNull(ArchiveCameraChange.prepare({ group(679) }, 1f, {}, { false }) { _, _, _ -> })
        var cancelled = false
        try {
            ArchiveCameraChange.prepare({ group(679) }, 1f,
                { if (cancelled) throw CancellationException("selection changed") },
                { cancelled = true; true }) { _, _, _ -> fail("published after cancel") }
            fail("lost cancellation")
        } catch (_: CancellationException) { assertTrue(cancelled) }
    }

    @Test fun readyGroupStillNeedsQueueLeadWhenArmed() {
        val ready = group(1)
        assertTrue(ArchiveCameraChange.canArmAt(ready, 5_234L, 1.5f))
        assertFalse(ArchiveCameraChange.canArmAt(ready, 5_235L, 1.5f))
        assertFalse(ArchiveCameraChange.canArmAt(ready, 5_760L, 1f))
        assertTrue(ArchiveCameraChange.canArmAt(ready.copy(adaptive = false), 5_759L, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(ready, Long.MAX_VALUE, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(ready, -1L, 1f))
    }

    @Test fun outputWaitTracksMediaDistanceAtSlowSpeedWithABound() {
        assertEquals(13_520L,ArchiveCameraChange.outputBudgetMs(15_760_000L,10_000L,0.5f))
        assertEquals(8_000L,ArchiveCameraChange.outputBudgetMs(15_760_000L,10_000L,1f))
        assertEquals(18_000L,ArchiveCameraChange.outputBudgetMs(15_760_000L,0L,0.25f))
    }

    @Test fun slowerPlaybackCanUseAnEarlierIdrWithoutLosingAnyWallClockLead() {
        val spec = ArchiveVideoSplice.Spec(Any(),1,2_000_000L,4_000_000L,setOf(0),true)
        for ((speed,lead) in listOf(0.25f to 87_500L, 0.5f to 175_000L, 1f to 350_000L, 2f to 700_000L)) {
            assertEquals(lead,ArchiveCameraChange.queueLeadUs(speed))
            val last = (spec.startUs-lead-1)/1000
            assertTrue(ArchiveCameraChange.canArmAt(spec,last,speed))
            assertFalse(ArchiveCameraChange.canArmAt(spec,last+1,speed))
        }
        assertTrue(ArchiveCameraChange.canArmAt(spec,1800L,0.5f))
        assertFalse(ArchiveCameraChange.canArmAt(spec,1800L,1f))
    }

    @Test fun retryUsesActualBoundaryWithoutExtendingTheWholeHandoff() {
        val start = 100_000L
        assertEquals(108_000L,ArchiveCameraChange.submissionDeadlineMs(start,start,5_760_000,0,1f))
        // The first unread boundary was missed. The second starts after the
        // initial eight-second deadline, even though the session is healthy.
        assertEquals(114_000L,ArchiveCameraChange.submissionDeadlineMs(start,start+6000,11_520_000,6000,1f))
        assertEquals(118_000L,ArchiveCameraChange.submissionDeadlineMs(start,start+12000,16_000_000,12000,1f))
        assertNull(ArchiveCameraChange.submissionDeadlineMs(start,start+12000,16_000_001,12000,1f))
        assertNull(ArchiveCameraChange.submissionDeadlineMs(start,start,5_760_000,0,0.25f))
        assertNull(ArchiveCameraChange.submissionDeadlineMs(start,start,1_000_000,1000,1f))
        assertNull(ArchiveCameraChange.submissionDeadlineMs(start,start-1,1_000_000,0,1f))
        assertNull(ArchiveCameraChange.submissionDeadlineMs(start,start,1_000_000,0,Float.NaN))
        assertEquals(118_000L,ArchiveCameraChange.outputLimitMs(start))
    }

    @Test fun leadAndBudgetsRespectSpeedAndBounds() {
        assertEquals(525_000L, ArchiveCameraChange.queueLeadUs(1.5f))
        assertEquals(3840L, ArchiveCameraChange.preparationMs(5_760_000L, 1.5f))
        assertEquals(3000L, ArchiveCameraChange.preparationMs(400_000L, 1f))
        assertEquals(6000L, ArchiveCameraChange.preparationMs(99_000_000L, 1f))
    }

    @Test fun pinnedMainStaysFullSizeAndInheritedFeedsReturnToFullSizeWhenRemoved() {
        val original = (0..7).associate { "camera-$it" to 1080 }
        val pinned = setOf("camera-0")
        for (n in 1..8) {
            val requested = original.entries.take(n).associate { it.toPair() }
            val actual = ArchiveCameraChange.localHeights(requested, pinned)
            assertEquals(1080, actual["camera-0"])
            assertEquals(if (n > 4) n - 1 else 0, actual.values.count { it == 540 })
        }
        assertTrue(original.values.all { it == 1080 })
        assertEquals(original, ArchiveCameraChange.localHeights(original, original.keys))
        val mixed = original + ("camera-1" to 720)
        val mixedPins = pinned + "camera-1" + "camera-2"
        val adjusted = ArchiveCameraChange.localHeights(mixed, mixedPins)
        assertEquals(listOf(1080,720,1080,540,540,540,540,540),adjusted.values.toList())
        val fit = mixed.filterKeys { it in setOf("camera-0","camera-1","camera-2","camera-3") }
        assertEquals(fit, ArchiveCameraChange.localHeights(fit, mixedPins))
    }

    @Test fun fifthCameraFitsWhenFour1080pSourcesIncludeInheritedQuality() {
        val requested = mapOf("main" to 1080, "ver" to 1080, "ham" to 1080, "nor" to 1080, "had" to 540)
        val pinned = setOf("main", "had")
        assertEquals(mapOf("main" to 1080, "ver" to 540, "ham" to 540, "nor" to 540, "had" to 540),
            ArchiveCameraChange.localHeights(requested, pinned))
        assertEquals(requested - "had", ArchiveCameraChange.localHeights(requested - "had", pinned))
        assertEquals(requested, ArchiveCameraChange.localHeights(requested, requested.keys))
    }

    @Test fun s22PairCanUseGroup436ButNeverArmsLate() = runBlocking<Unit> {
        suspend fun pick(pair:Boolean, late:Boolean):Int? {
            var position=2_508_275L+355L
            return ArchiveCameraChange.prepare(
                next={ minimum -> group(maxOf(minimum,((position+350)/5760+1).toInt())) },
                speed=1f,current={},positionMs={ position },startupMediaPreparation=true,
                shortPairProbe=pair,load={
                    position+=if (late && it.group==436) 2_500L else 771L
                    true
                }
            ) { _,_,_ -> }.also { assertTrue(ArchiveCameraChange.canArmAt(it!!,position,1f)) }?.group
        }
        assertEquals(437,pick(false,false))
        assertEquals(436,pick(true,false))
        assertEquals(437,pick(true,true))
    }

    @Test fun latePreparationUsesTheNextVerifiedCutOfTheSameParentWithoutRefetch() = runBlocking<Unit> {
        val parent = group(173)
        var position = parent.startUs / 1000 + 800
        var calls = 0
        val ready = ArchiveCameraChange.prepare(
            next = { minimum ->
                assertTrue(minimum <= 173)
                val offset = if (calls == 0) 1_920_000L else 3_840_000L
                parent.copy(startUs = parent.startUs + offset, internalCut = true)
            },
            speed = 1f, current = {}, positionMs = { position }, startupMediaPreparation = true,
            load = { calls++; position += 1300; true },
        ) { _,_,_ -> }
        assertEquals(1,calls)
        assertEquals(parent.startUs + 3_840_000L,ready?.startUs)
        assertTrue(ArchiveCameraChange.canArmAt(requireNotNull(ready),position,1f))
    }

    @Test fun queuedBackupAvoidsSkippingAnEntireParentJustBeforeItsStart() = runBlocking<Unit> {
        val parent = group(174)
        var position = parent.startUs / 1000 - 600
        var loaded = false
        val ready = ArchiveCameraChange.prepare(
            next = { minimum ->
                if (minimum > 174) group(minimum)
                else if (loaded) parent.copy(startUs = parent.startUs + 1_920_000L,internalCut = true)
                else parent
            }, speed = 1f, current = {}, positionMs = { position }, startupMediaPreparation = true,
            laterCutQueued = { it.group == 174 },
            load = { assertEquals(174,it.group); position += 900; loaded = true; true },
        ) { _,_,_ -> }
        assertEquals(parent.startUs+1_920_000L,ready?.startUs)
    }

    @Test fun rearmDoesNotCancel177WhileReplacementIndexIsBeingBuilt() = runBlocking<Unit> {
        val parent = group(177)
        var position = parent.startUs / 1000 - 1900
        var polls = 0
        var indexed = false
        val loads = mutableListOf<Int>()
        val cut = parent.copy(startUs = parent.startUs + 1_920_000L, internalCut = true)
        val result = ArchiveCameraChange.prepare(
            next = { minimum ->
                assertEquals(177, minimum)
                when {
                    indexed -> cut
                    position < parent.startUs / 1000 - 350 -> parent
                    else -> { polls++; group(178) }
                }
            }, speed = 1f, current = {}, discardedGroup = 176, positionMs = { position },
            laterCutQueued = { it.group == 177 },
            load = {
                loads += it.group
                position += 1575
                kotlinx.coroutines.withTimeout(2000) { while (polls == 0) kotlinx.coroutines.delay(10) }
                indexed = true
                true
            },
        ) { _,_,_ -> }
        assertEquals(listOf(177), loads)
        assertEquals(cut,result)
    }

    @Test fun rearmMovesForwardOnceIfTheReplacementHasNoMatchingCut() = runBlocking<Unit> {
        val loads = mutableListOf<Int>()
        val result = ArchiveCameraChange.prepare(
            next = { group(177 + loads.size) }, speed = 1f, current = {}, discardedGroup = 176,
            positionMs = { 177 * 5760L - 1900L }, laterCutQueued = { true },
            load = { loads += it.group; true },
        ) { _,_,_ -> }
        assertNull(result)
        assertEquals(listOf(177,178), loads)
    }

    @Test fun indexLoadCanYieldOnceOnlyForALaterParentAndAnUnclaimedQueuedCut() {
        val route = ArchiveVideoSplice<String>()
        assertTrue(route.arm(group(176).copy(internalCut = true)))
        assertFalse(route.yieldIndexLoad(176,176,true))
        assertFalse(route.yieldIndexLoad(176,180,false))
        assertFalse(route.yieldIndexLoad(175,180,true))
        assertTrue(route.yieldIndexLoad(176,180,true))
        assertFalse(route.yieldIndexLoad(176,180,true))
        assertTrue(route.cancelBeforeRead("candidate"))
        assertFalse(route.yieldIndexLoad(176,180,true))
    }

    @Test fun lateQueueDiscoveryCannotStealParent445DuringRemoval() = runBlocking<Unit> {
        var loaded = false
        val result = ArchiveCameraChange.prepare(
            next = { minimum ->
                if (loaded && minimum < 445) group(444).copy(internalCut = true) else group(445)
            }, speed = 1f, current = {}, positionMs = { 445 * 5760L - 4200L },
            startupMediaPreparation = true, inputsReady = { true },
            load = { loaded = true; true },
        ) { outcome, _, _ -> assertEquals("READY", outcome) }
        assertEquals(445, result?.group)
    }

    @Test fun coldReadAfter441ReservesMeasuredRunwayButLocal442StillWins() = runBlocking<Unit> {
        for (warm in listOf(true, false)) {
            var now = 442 * 5760L - 570L - 3313L
            val loaded = mutableListOf<Int>()
            val result = ArchiveCameraChange.prepare(
                next = { minimum -> group(maxOf(if (loaded.isEmpty()) 441 else 442, minimum)) },
                speed = 1f, current = {}, positionMs = { now }, startupMediaPreparation = true,
                inputsReady = { it == 442 && warm }, laterCutQueued = { true },
                load = {
                    loaded += it.group
                    now += if (it.group == 441) 3313L else if (warm) 20L else 4576L
                    true
                },
            ) { _,_,_ -> }
            val expected = if (warm) 442 else 443
            assertEquals(listOf(441, expected), loaded)
            assertEquals(expected, result?.group)
            assertTrue(ArchiveCameraChange.canArmAt(result!!, now, 1f))
        }
    }

    @Test fun queuedCutMustClearLiveLeadAndStayInsideParent() {
        val spec = group(441)
        val now = spec.startUs / 1000L + 1570L
        val cut = spec.startUs + 1920000L
        val stale = listOf(spec.startUs, cut - 1, cut, spec.endUs)
        assertFalse(ArchiveCameraChange.hasFutureCut(spec, now, 1f, stale))
        assertTrue(ArchiveCameraChange.hasFutureCut(spec, now, 1f, stale + (cut + 1)))
        assertFalse(ArchiveCameraChange.hasFutureCut(spec, now, 2f, listOf(cut + 1)))
        assertFalse(ArchiveCameraChange.hasFutureCut(spec, now, 1f, listOf(cut + 1), cut - 59_999))
        assertTrue(ArchiveCameraChange.hasFutureCut(spec, now, 1f, listOf(cut + 1), cut - 60_000))
    }

    @Test fun slowIncumbentSkipsDoomed445WithoutSkippingWarmOrFastInputs() = runBlocking<Unit> {
        val parent = group(445)
        val cuts = listOf(parent.startUs + 1_920_000L, parent.startUs + 3_840_000L)
        val internal = parent.copy(startUs=cuts.first(),internalCut=true)
        val at = 445 * 5760L + 559L
        for ((duration,warm) in listOf(3377L to false,3377L to true,550L to false)) {
            val loads = mutableListOf<Int>()
            val result = ArchiveCameraChange.prepare(
                next = { floor -> if (floor <= 445) internal else group(floor) },
                speed = 1f, current = {}, positionMs = { at }, startupMediaPreparation = true,
                coldCutTooClose = { ArchiveCameraChange.coldInternalCutTooClose(it,at,1f,cuts,duration) },
                inputsReady = { warm }, laterCutQueued = { true },
                load = { loads += it.group; true },
            ) { _,_,_ -> }
            val expected = if (duration == 3377L && !warm) 446 else 445
            assertEquals(listOf(expected), loads)
            assertEquals(expected, result?.group)
        }
    }

    @Test fun final447ReadCanUseLaterQueuedCutWithinOriginalHardCap() = runBlocking<Unit> {
        val parent = group(447)
        val cut = parent.copy(startUs=parent.startUs+1_920_000L,internalCut=true)
        var now = 447 * 5760L - 7938L - 2931L
        val reports = mutableListOf<Triple<String,Int,Long>>()
        val loads = mutableListOf<Int>()
        val result = ArchiveCameraChange.prepare(
            next = { floor ->
                when {
                    loads.isEmpty() -> group(445).copy(internalCut=true)
                    loads.size == 1 -> group(maxOf(floor,446))
                    else -> cut
                }
            }, speed=1f, current={}, positionMs={now}, startupMediaPreparation=true,
            load = { target ->
                loads += target.group
                now += if (target.group == 445) 2931L else 8100L
                true
            },
        ) { outcome,number,budget -> reports += Triple(outcome,number,budget) }
        assertEquals(listOf(445,447),loads)
        assertEquals("BOUNDARY_MOVED",reports.first().first)
        assertEquals(Triple("READY",447,10_000L),reports.last())
        assertEquals(cut,result)
        assertTrue(ArchiveCameraChange.canArmAt(cut,now,1f))
        assertFalse(ArchiveCameraChange.canArmAt(parent,now,1f))
    }

    @Test fun optionalReadsYieldOnlySurplusAndNeverSpendFourSecondReserve() {
        assertEquals(0L,ArchiveCameraChange.optionalPauseMs(3053,1f))
        assertEquals(0L,ArchiveCameraChange.optionalPauseMs(8000,2f))
        assertEquals(1000L,ArchiveCameraChange.optionalPauseMs(5000,1f))
        assertEquals(2000L,ArchiveCameraChange.optionalPauseMs(12000,2f))
        assertEquals(8000L,ArchiveCameraChange.optionalPauseMs(27000,1f))
        assertEquals(0L,ArchiveCameraChange.optionalPauseMs(27000,Float.NaN))
    }

    @Test fun build22RetryReusesFourInputsAndTries207Before208OnlyWithReserve() = runBlocking<Unit> {
        for (reserve in listOf(1000L,15000L)) {
            var now = 207*5760L - 600L - 3313L
            val loaded=mutableListOf<Int>()
            val result=ArchiveCameraChange.prepare(
                next={ minimum -> group(maxOf(if(loaded.isEmpty())206 else 207,minimum)) },
                speed=1f,current={},positionMs={now},startupMediaPreparation=true,
                laterCutQueued={true},lastQueuedCutUs={it.startUs+1920000L},
                singleMissingReadMs={1217L},programmeReserveMs={reserve},
                load={loaded+=it.group; now+=if(it.group==206)3313L else 10L; true}
            ){_,_,_->}
            assertEquals(listOf(206,if(reserve==1000L)208 else 207),loaded)
            assertEquals(loaded.last(),result?.group)
        }
    }


    @Test fun surplusVideoWorkersRequireMeasuredCapacityAndProtectProgramme() {
        val c = ArchiveStartupClock(1000, 1f, true, true, recentReadMs = 700,
            programmeBufferMs = 16000, incumbentLabels = setOf("programme"))
        assertEquals(4, ArchiveCameraChange.cameraReadLimit(8,c,0,3,8))
        assertEquals(2, ArchiveCameraChange.cameraReadLimit(6,c,0,3,6))
        assertEquals(1, ArchiveCameraChange.cameraReadLimit(4,c,0,3,8))
        assertEquals(1, ArchiveCameraChange.cameraReadLimit(8,c,8000,3,8))
        assertEquals(1, ArchiveCameraChange.cameraReadLimit(8,c.copy(recentReadMs=0),0,3,8))
        assertEquals(1, ArchiveCameraChange.cameraReadLimit(8,c.copy(advancing=false),0,3,8))
    }
}
