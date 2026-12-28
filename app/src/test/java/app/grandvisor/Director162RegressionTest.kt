package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class Director162RegressionTest {
    private data class Report(val race: String, val visit: DirectorPitVisit, val exit: Long)
    private val reports by lazy {
        requireNotNull(javaClass.getResourceAsStream("/director-162-pits.csv")).bufferedReader().useLines {
            it.drop(1).map { line ->
                val (race, driver, start, end) = line.split(",")
                Report(race,DirectorPitVisit(driver,start.toLong()),end.toLong())
            }.toList()
        }
    }

    @Test fun replayFieldEdgesWithExplicitAndAutomaticLimits() {
        assertEquals(11,reports.size)
        for ((race,rows) in reports.groupBy { it.race }) {
            val admission = DirectorPitAdmission()
            var peak = 0
            for (time in rows.flatMap { listOf(it.visit.enteredUtc,it.exit) }.distinct().sorted()) {
                val active = rows.filter { time in it.visit.enteredUtc until it.exit }.map { it.visit }
                val exits = rows.filter { time >= it.exit }.associate { it.visit.driver to it.exit }
                val frame = DirectorPitFrame(active,exits)
                admission.observe(1,frame,emptySet())
                val offers = rows.mapTo(hashSetOf()) { it.visit.driver }
                val available = admission.available(frame,offers,directorOnboardLimit(0),time)
                assertEquals(active,available)
                assertEquals(active.take(4),admission.available(frame,offers,directorOnboardLimit(4),time))
                assertEquals(active,directorPitBatch(available,offers,emptySet(),emptySet(),9))
                peak = maxOf(peak,available.size)
            }
            assertEquals(if (race == "Australia") 5 else 3,peak)
        }
        assertEquals(9,directorOnboardLimit(0))
        assertEquals(6,directorOnboardLimit(6))
    }

    @Test fun albonExitingDoesNotCancelHamiltonOrBlockReadyGaslyAndAntonelli() {
        val rows = reports.filter { it.race == "Australia" }
        val active = rows.drop(1).map { it.visit }
        val admission = DirectorPitAdmission()
        val frame = DirectorPitFrame(active,mapOf("22" to rows.first().exit))
        admission.observe(1,frame,setOf("22"))
        val first = directorPitBatch(active,emptySet(),emptySet(),emptySet(),8)
        assertEquals(listOf("23"),first.map { it.driver })
        admission.requested(first)
        val available = active.mapTo(hashSetOf()) { it.driver }
        val after = DirectorPitFrame(active.drop(1),frame.observedOutsidePit + ("23" to rows[1].exit))
        admission.observe(1,after,emptySet())
        val others = admission.available(after,available,8,rows[1].exit)
        assertEquals(listOf("44","10","12"),others.map { it.driver })
        val ready = directorPitBatch(others,setOf("10","12"),emptySet(),setOf("44"),8)
        assertEquals(listOf("10","12"),ready.map { it.driver })
        admission.requested(ready)
        admission.observe(1,after,setOf("10","12"))
        assertEquals("44",admission.available(after,available,6).single().driver)
    }

    @Test fun aDraftReservesCapacityButCannotOpenTheLowerRowOrClaimCoverage() {
        val capacity = DirectorCapacity(9,4,6,10,2,pending=1)
        assertEquals(4,capacity.visibleRoom)
        assertEquals(4,capacity.free)
        assertEquals(2,capacity.previewRoom)
        val shown = capacity.copy(visible=5,pending=0)
        assertEquals(capacity.free,shown.free)
        assertEquals(0,shown.copy(physicalLimit=6).free)
        assertEquals(0,capacity.copy(visibleLimit=4).free)
        val shot = DirectorShotPresentation()
        shot.installed(200)
        assertFalse(shot.hasSubmitted)
        assertTrue(shot.submitted(1500))
        assertFalse(shot.submitted(1600))
        assertEquals(100L,shot.submittedDurationMs(1600))
    }

    @Test fun emptyProgrammeAndFifthOnboardAtPhoneAndTelevisionSizes() {
        for ((w,h) in listOf(2316f to 1080f,1280f to 597f,1920f to 1080f)) {
            for (mode in listOf(LayoutMode.F1_MAP_WRAP,LayoutMode.F1_MAP_COLUMNS)) {
                fun plan(n: Int) = Layouts.withF1Panels(mode,n+1,w,h,true,true,w*0.27363f,100f)
                val empty = plan(0)
                val full = empty.slots.single()
                assertTrue(full.w > plan(1).slots.first().w)
                assertEquals(empty.feeds.w,full.w,0.1f)
                if (w == 2316f) assertEquals(1682f,full.w,1f)
                for (n in listOf(0,1,4,5,9,4,1,0)) {
                    val p = plan(n)
                    val main = p.slots.first()
                    val others = p.slots.drop(1)
                    assertEquals(Layouts.logoMapOver(main), p.map)
                    assertTrue(others.none { p.map.overlaps(it) })
                    assertTrue(p.slots.none { p.tower.overlaps(it) })
                    if (n == 0) assertEquals(full,main)
                    else if (n <= 4) assertEquals(1,others.map { it.x }.distinct().size)
                    else if (mode == LayoutMode.F1_MAP_WRAP) {
                        assertEquals(0f,main.y,0.01f)
                        assertTrue(others.any { it.x < main.x+main.w && it.y >= main.y+main.h })
                    } else assertEquals(2,others.map { it.x }.distinct().size)
                }
            }
        }
    }

    @Test fun measureBothSidesOnlyDuringObservedProgrammeTimeForEveryOutput() {
        for (route in MovingCameraPool.Route.entries) for (secure in listOf(false,true)) for (live in listOf(false,true)) {
            val output = MovingCameraPool.Output(route,secure,live,route == MovingCameraPool.Route.GRANDVISOR)
            val key = DirectorEventCoverage.Key(DirectorView.BATTLE_PAIR,100,listOf("4","44"))
            val coverage = DirectorEventCoverage()
            val results = mutableListOf<DirectorEventCoverage.Result>()
            fun tick(t: Long, drivers: Set<String>, epoch: Long = 1, active: Boolean = true) =
                coverage.sample(epoch,output,t,if (active) setOf(key) else emptySet(),drivers) { results.add(it) }
            val both = key.drivers.toSet()
            tick(100,setOf("4"))
            tick(600,both)
            tick(1100,both)
            tick(1100,both)
            tick(3100,both)
            tick(3600,setOf("44"))
            tick(3800,emptySet(),active=false)
            val result = results.single()
            assertEquals(600L,result.first)
            assertEquals(500L,result.togetherMs)
            assertEquals(2000L,result.unobservedMs)
            assertEquals("ENDED",result.reason)
            tick(4000,setOf("4"))
            tick(200,both,epoch=2)
            assertNull(results.last().first)
            assertEquals("DISCONTINUITY",results.last().reason)
        }
    }

    @Test fun priorityReadAndMainQualitySurviveHighCameraDemand() {
        assertTrue(CameraDemand.retainProgramme(1080,1080,true,false,false))
        assertTrue(CameraDemand.retainProgramme(1080,0,false,true,false))
        assertFalse(CameraDemand.retainProgramme(540,1080,true,true,false))
        assertFalse(CameraDemand.retainProgramme(1080,540,true,true,true))
        assertEquals(4000L,CameraDemand.cutReserveMs(9000,false))
        assertEquals(2000L,CameraDemand.cutReserveMs(9000,true))
        fun lanes(reads: Int, preparing: Int, tv: Boolean = false, pressure: Boolean = false) =
            CameraDemand.parallelLimit(40_000,reads,preparing,tv,pressure,false)
        assertEquals(1,CameraDemand.parallelLimit(8_000,0,0,false,false,false))
        assertEquals(0,CameraDemand.parallelLimit(8_000,0,0,false,false,true))
        assertEquals(0,CameraDemand.parallelLimit(5_999,0,0,false,false,false))
        assertEquals(4,lanes(0,0))
        assertEquals(2,lanes(0,2))
        assertEquals(0,lanes(1,0))
        assertEquals(0,lanes(0,0,pressure=true))
        assertEquals(1,lanes(0,0,tv=true))
        assertEquals(0,lanes(0,1,tv=true))
        assertEquals("6",A7PreviewPool.replaceable(listOf("44","6"),listOf("10","44")))
        assertNull(A7PreviewPool.replaceable(listOf("44","6"),listOf("6")))
        assertTrue(A7PreviewPool.lookaheadMs(false,40_000,4500) > 5_000)
        assertEquals(PickerWarmSelectionPolicy.PICKER_BUDGET_MS,A7PreviewPool.lookaheadMs(true,40_000,4500))
    }

    @Test fun trialReportsBlockedStageWithoutClaimingTheNextPreviewWorks() {
        val trial = CameraCapacityTrial(9,0,
            MovingCameraPool.Output(MovingCameraPool.Route.PHONE,false,false,false),this,1,1,listOf(0))
        trial.blocked("MEMORY_ADMISSION")
        repeat(4) { trial.blocked("CAPACITY") }
        assertEquals("CAPACITY",trial.timeoutReason)
        assertTrue(trial.diagnostics.contains("MEMORY_ADMISSION=1"))
        assertEquals(0,trial.best)
        trial.armed(100,500)
        assertEquals("CUT_NOT_PRESENTED",trial.timeoutReason)
    }
}
