package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ArchiveForwardBufferPolicyTest {
    @Test fun liveQualityUsesTheShorterBufferAndKeepsProgrammeReserve() {
        assertEquals(0L, app.grandvisor.tiled.ArchiveBufferPolicy.liveQualityBudgetMs(7_000L, 3_999L))
        assertEquals(500L, app.grandvisor.tiled.ArchiveBufferPolicy.liveQualityBudgetMs(4_500L, 7_000L))
        assertEquals(600L, app.grandvisor.tiled.ArchiveBufferPolicy.liveQualityBudgetMs(9_000L, 4_600L))
        assertEquals(3_000L, app.grandvisor.tiled.ArchiveBufferPolicy.liveQualityBudgetMs(60_000L, 60_000L))
    }

    private fun policy(producerMs: Long = 500): ArchiveForwardBufferPolicy =
        ArchiveForwardBufferPolicy().apply {
            val producer = ArchiveForwardBufferPolicy.ProductionWindow()
            repeat(6) { producer.record(producerMs, 6000, 1000L + it) }
            bindProduction(producer)
        }
    @Test fun staleSelectedAndProductionSamplesCannotQualifyLead() {
        val producer=ArchiveForwardBufferPolicy.ProductionWindow()
        val policy=ArchiveForwardBufferPolicy()
        policy.bindProduction(producer)
        policy.select(true,1,-1)
        fun sample(index:Int, now:Long) {
            producer.record(500,6000,now)
            for (child in 0..1) {
                val id=index.toLong()*2+child
                policy.startChild(id,child)
                policy.complete(id,500,6000,now)
            }
        }
        repeat(6) { sample(it,1000L+it) }
        sample(6,122000L)
        assertNull(policy.target(122000L,1f))
        assertNull(policy.optionalTarget(122000L,1f))
        repeat(7) { sample(7+it,122001L+it) }
        assertNotNull(policy.target(122010L,1f))
        assertNotNull(policy.optionalTarget(122010L,1f))
    }

    @Test fun selectedChildCaptionsAndUpstreamAreRequired() {
        val policy = policy(2500)
        policy.select(true, 1, 3)
        fun child(index: Int, first: Long) {
            repeat(6) {
                val task = first + it
                policy.startChild(task, index)
                policy.complete(task, 500, 5760, 1000L + it)
            }
        }
        child(0, 10); child(1, 20); child(2, 30)
        assertNull(policy.target(2000, 1f))
        child(3, 40)
        assertEquals(25_000_000L, policy.target(2000, 1f)?.highUs)
        assertEquals(27_780_000L, policy.target(2000, 1.5f)?.highUs)
        policy.select(true, 2, 3)
        assertNull(policy.target(2000, 1f))
        val slow = policy(6000)
        slow.reset(true)
        observe(slow, ArchiveForwardBufferPolicy.Lane.VIDEO, 100)
        observe(slow, ArchiveForwardBufferPolicy.Lane.AUDIO, 200)
        assertNull(slow.target(2000, 1f))
    }

    @Test fun selectedRetriesRestoreDefaultAndCannotCountAsCleanDelivery() {
        val policy = policy(2500)
        policy.select(true, 1, 3)
        fun child(index: Int, first: Long, count: Int = 6, retry: Int = 0) {
            repeat(count) {
                val task = first + it
                policy.startChild(task, index, retry)
                policy.complete(task, 500, 5760, 1000L + it)
            }
        }
        child(0, 10); child(1, 20); child(3, 30)
        assertNotNull(policy.target(2000, 1f))
        child(2, 40, 1, 1) // Unselected alternate source.
        assertNotNull(policy.target(2000, 1f))
        child(3, 50, 1, 1)
        assertNull(policy.target(2000, 1f))
        child(0, 60); child(1, 70); child(3, 80, 5)
        assertNull(policy.target(2000, 1f))
        child(3, 90, 1)
        assertNotNull(policy.target(2000, 1f))
        policy.startChild(100, 0)
        policy.failure(100)
        assertNull(policy.target(2000, 1f))
        policy.startChild(100, 0, 1)
        policy.complete(100, 1, 5760, 2000)
        child(1, 110); child(3, 120); child(0, 130, 5)
        assertNull(policy.target(2000, 1f))
        child(0, 140, 1)
        assertNotNull(policy.target(2000, 1f))
    }

    private fun observe(policy: ArchiveForwardBufferPolicy, lane: ArchiveForwardBufferPolicy.Lane,
                        first: Long, duration: Long = 500, segment: Long = 6000) {
        repeat(6) {
            val id = first + it
            policy.start(id, lane)
            policy.complete(id, duration, segment, 1000L + it)
        }
    }

    @Test fun audioUnderrunYieldsBothMeasuredHoldsDespiteHealthyUpstreamReserve() {
        val policy = policy()
        val recovery = ProgrammeRecovery()
        policy.bindProgrammeRecovery(recovery)
        policy.select(true, 1, -1)
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 10)
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 20)
        policy.beginCameraEdit(2000L)
        assertNotNull(policy.target(2000L, 1f))
        assertEquals(ArchiveForwardBufferPolicy.HoldReason.CAMERA_EDIT, policy.distantLoadHold(2000L, 30_000_000L, 1f))
        recovery.underrun(2100L, 500L)
        assertNull(policy.target(2100L, 1f))
        assertNull(policy.optionalTarget(2100L, 1f))
        assertNull(policy.distantLoadHold(2100L, 30_000_000L, 1f))
        policy.endCameraEdit()
        recovery.pcmWritten(0L, 2120L)
        recovery.position(0L, 2120L)
        recovery.pcmWritten(450_000L, 2590L)
        recovery.position(490_000L, 2610L)
        assertNull(policy.target(2610L, 1f))
        recovery.position(500_000L, 2620L)
        assertNotNull(policy.target(2620L, 1f))
        assertNull(policy.distantLoadHold(2620L, 30_000_000L, 1f))
    }
    @Test fun needsBothMeasuredMediaLanesAndPreservesConservativeSpeedMargin() {
        val policy = policy()
        policy.reset(true)
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 10)
        assertNull(policy.target(2000, 1f))
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 20)
        assertEquals(25_000_000L, policy.target(2000, 1f)?.highUs)
        assertEquals(19_000_000L, policy.target(2000, 1f)?.lowUs)
        assertEquals(25_000_000L, policy.target(2000, 1.5f)?.highUs)
        assertNull(policy.target(2000, 2f))
        assertNull(policy.target(130000, 1f))
    }
    @Test fun slowSourceAndGenerationChangesRestoreNormalPolicy() {
        val policy = policy()
        policy.reset(true)
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 1, 4500)
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 10)
        assertNotNull(policy.target(2000, 1f))
        assertNull(policy.target(2000, 1.5f))
        policy.start(99, ArchiveForwardBufferPolicy.Lane.VIDEO)
        policy.reset()
        policy.complete(99, 1, 6000, 2000)
        assertNull(policy.target(2000, 1f))
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 100)
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 200)
        assertNotNull(policy.target(2000, 1f))
        policy.reset(false)
        assertNull(policy.target(2000, 1f))
    }
    @Test fun transferForecastSeparatesPendingFromIdleLanesAndRejectsUnknownOrExpired() {
        val policy = policy()
        policy.select(true, 1, 2)
        for (lane in 0..2) repeat(6) { n ->
            val task = lane*100L+n
            policy.startChild(task,lane,startedMs=1000L+n)
            policy.complete(task,500,6000,1500L+n,(lane+1)*1024L+n)
        }
        val idle = policy.transferForecast(2000)!!
        assertEquals(0L,idle.pending)
        assertEquals(6*1024L+15,idle.next)
        policy.startChild(999L,0,startedMs=2000)
        val started = policy.transferForecast(2001)!!
        assertEquals(1029L,started.pending)
        assertEquals(5*1024L+10,started.next)
        policy.startChild(1000L,1) // unclocked task makes estimate unknown
        assertNull(policy.transferForecast(2001))
        policy.cancel(1000L); policy.cancel(999L)
        assertEquals(idle,policy.transferForecast(2002))
        assertNull(policy.transferForecast(122000))
        policy.startChild(999L,0,startedMs=2000)
        policy.startChild(999L,0,startedMs=2000)
        policy.cancel(999L)
        assertNull(policy.transferForecast(2002)) // overwritten task is not complete evidence
        policy.select(true, 3, 2)
        assertNull(policy.transferForecast(2002))
    }

    @Test fun optionalQualificationRejectsOverrunWithoutChangingMandatoryPolicy() {
        val policy = policy()
        policy.select(true, 1, 2)
        for (lane in 0..2) repeat(6) { n ->
            val id = lane * 100L+n
            policy.startChild(id,lane,startedMs=500L+n)
            policy.complete(id,500,6000,1000L+n)
        }
        val mandatory = policy.target(2000,1.5f)
        assertNotNull(mandatory)
        assertEquals(mandatory,policy.optionalTarget(2000,1.5f))
        policy.startChild(999L,0,startedMs=2000L)
        assertNotNull(policy.optionalTarget(2500,1.5f))
        assertNull(policy.optionalTarget(2501,1.5f))
        assertEquals(mandatory,policy.target(2501,1.5f))
        policy.cancel(999L)
        assertEquals(mandatory,policy.optionalTarget(2501,1.5f))
        policy.startChild(1000L,2)
        assertNull(policy.optionalTarget(2501,1.5f))
        assertEquals(mandatory,policy.target(2501,1.5f))
    }

    @Test fun actualSchedulerInventoryMustAgreeWithSelectedPendingAndRejectRetiredEpoch() {
        val policy = ArchiveForwardBufferPolicy(guardInFlightService = true)
        val production = ArchiveForwardBufferPolicy.ProductionWindow()
        val scheduler = ArchiveForwardBufferPolicy.SchedulerWindow()
        val epoch = scheduler.begin()
        repeat(6) { production.record(500,6000,1000L+it) }
        policy.bindProduction(production,scheduler)
        policy.select(true,1,-1)
        for (lane in 0..1) repeat(6) { n ->
            val id = lane*100L+n
            policy.startChild(id,lane,startedMs=1000L+n)
            policy.complete(id,500,6000,1500L+n,1024L)
        }
        assertNull(policy.target(2000,1f))
        scheduler.observe(epoch,2000,3,0)
        assertNotNull(policy.target(2000,1f))
        scheduler.observe(epoch,2001,3,1) // playback thread enqueued video; callback not yet delivered
        assertNull(policy.target(2001,1f))
        assertNull(policy.transferForecast(2001))
        policy.startChild(999,0,startedMs=2001)
        assertNull(policy.target(2001,1f)) // Unknown HTTP range cannot qualify a guarded hold.
        assertNull(policy.transferForecast(2001)?.declaredPending)
        policy.cancel(999)
        policy.startChild(1000,0,startedMs=2001,requestedBytes=4096L)
        assertNotNull(policy.target(2001,1f))
        assertEquals(4096L,policy.transferForecast(2001)?.declaredPending)
        policy.startChild(1001,0,startedMs=2001,requestedBytes=1024L)
        assertNull(policy.target(2001,1f)) // One loader flag cannot establish two tasks.
        policy.cancel(1001)
        policy.cancel(1000)
        assertNull(policy.target(2001,1f))
        scheduler.observe(epoch,2002,3,0)
        assertNotNull(policy.target(2002,1f))
        assertNull(policy.target(4003,1f))
        val replacement = scheduler.begin()
        scheduler.observe(epoch,4003,3,0)
        assertNull(policy.target(4003,1f))
        scheduler.observe(replacement,4003,3,0)
        assertNotNull(policy.target(4003,1f))
    }

    @Test fun guardedTaskCollisionCannotRequalifyFromFreshSamplesUntilLifecycleReset() {
        val policy = ArchiveForwardBufferPolicy(guardInFlightService = true)
        val producer = ArchiveForwardBufferPolicy.ProductionWindow()
        repeat(6) { producer.record(500, 6000, 1000L + it) }
        policy.bindProduction(producer)
        policy.select(true, 1, -1)
        fun qualify(first: Long) {
            for (lane in 0..1) repeat(6) { n ->
                val task = first + lane * 100L + n
                policy.startChild(task, lane, startedMs = 1000L + n)
                policy.complete(task, 500, 6000, 1500L + n, 1024L)
            }
        }
        qualify(0)
        assertNotNull(policy.target(2000, 1f))
        policy.startChild(999L, 0, startedMs = 2000L)
        policy.startChild(999L, 0, startedMs = 2000L)
        // Internal retry/failure invalidation is not an explicit reset.
        policy.startChild(800L, 0, retryCount = 1, startedMs = 2000L)
        policy.startChild(801L, 1, startedMs = 2000L)
        policy.failure(801L)
        qualify(1000)
        assertNull(policy.target(2001, 1f))
        assertNull(policy.optionalTarget(2001, 1f))
        assertNull(policy.transferForecast(2001))
        policy.reset()
        qualify(2000)
        assertNotNull(policy.target(2001, 1f))
    }

    @Test fun bytePressureNeverCutsBelowMeasuredLowWatermark() {
        val hold = ArchiveBufferHold()
        val target = ArchiveForwardBufferPolicy.Target(19_000_000L, 25_000_000L, 1L)
        val highBytes = 81L * 1024 * 1024
        assertFalse(hold.hold(target, 18_999_999L, highBytes))
        assertTrue(hold.hold(target, 20_000_000L, highBytes))
        assertTrue(hold.hold(target, 20_000_000L, 1L))
        assertFalse(hold.hold(target, 18_999_999L, highBytes))
        assertTrue(hold.hold(target, 25_000_000L, 1L))
        assertFalse(hold.hold(null, 25_000_000L, highBytes))
        assertFalse(hold.hold(target.copy(generation = 2L), 20_000_000L, 1L))
    }

    @Test fun independentlySelectedByteTrialsPreserveTimeFloorAndGeneration() {
        val target = ArchiveForwardBufferPolicy.Target(19_000_000L, 25_000_000L, 1L)
        for (mib in listOf(36, 48, 55)) {
            val hold = ArchiveBufferHold(mib)
            val cap = mib.toLong() * 1024 * 1024
            assertEquals(cap, hold.softBudgetBytes)
            assertFalse(hold.hold(target, 20_000_000L, cap - 1))
            assertFalse(hold.hold(target, 18_999_999L, cap))
            assertTrue(hold.hold(target, 20_000_000L, cap))
            assertTrue(hold.hold(target, 20_000_000L, cap - 1))
            assertFalse(hold.hold(target.copy(generation = 2), 20_000_000L, cap - 1))
            assertFalse(hold.hold(null, 30_000_000L, cap))
        }
        assertTrue(runCatching { ArchiveBufferHold(1) }.isFailure)
    }

    @Test fun retiredProductionWindowCannotQualifyAnotherSession() {
        val policy = policy()
        policy.reset(true)
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 1)
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 10)
        assertNotNull(policy.target(2000, 1f))
        policy.unbindProduction()
        policy.reset(true)
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 100)
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 200)
        assertNull(policy.target(2000, 1f))
    }

    @Test fun cancelledAndInvalidLoadsCannotQualify() {
        val policy = policy()
        policy.reset(true)
        observe(policy, ArchiveForwardBufferPolicy.Lane.VIDEO, 1)
        observe(policy, ArchiveForwardBufferPolicy.Lane.AUDIO, 10)
        policy.start(40, ArchiveForwardBufferPolicy.Lane.VIDEO)
        policy.cancel(40)
        policy.complete(40, 99999, 6000, 2000)
        assertNotNull(policy.target(2000, 1f))
        policy.start(41, ArchiveForwardBufferPolicy.Lane.VIDEO)
        policy.complete(41, 99999, 6000, 2000)
        assertNull(policy.target(2000, 1f))
    }
}
