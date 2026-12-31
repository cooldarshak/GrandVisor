package app.grandvisor

import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ParallelCameraPreparationTest {
    @Test fun cancelledBeforeGrantMayRejoinWithoutResettingTheDistinctBudget() = runBlocking<Unit> {
        val workers=ParallelCameraPreparation<String>(1)
        val completed=CompletableDeferred<Unit>()
        assertTrue(workers.submit(this,"ant",1,1,{ throw it }) { fail() })
        workers.retain { false }
        assertTrue(workers.submit(this,"ant",2,1,{ throw it }) { completed.complete(Unit) })
        withTimeout(2000L) { completed.await() }
        assertFalse(workers.submit(this,"ant",3,1,{ throw it }) { fail() })
        assertTrue(workers.submit(this,"had",4,1,{ throw it }) { fail() })
        workers.retain { false }
        assertFalse(workers.submit(this,"nor",5,1,{ throw it }) { fail() })
    }

    @Test fun cancelledParentCannotOccupyAWorkerOrSpendANewAttempt() = runBlocking<Unit> {
        val pool=ParallelCameraPreparation<String>(1)
        val parent=kotlinx.coroutines.Job().also { it.cancel() }
        val cancelled=kotlinx.coroutines.CoroutineScope(coroutineContext + parent)
        assertFalse(pool.submit(cancelled,"manual",100,1,{ throw it }) { fail() })
        assertTrue(pool.drained())
        assertTrue(pool.submit(this,"manual",101,1,{ throw it }) { })
        kotlinx.coroutines.yield()
        assertTrue(pool.drained())
    }

    @Test fun cancellationBeforeFirstDispatchIsReapedOnTheOwner() = runBlocking<Unit> {
        val pool=ParallelCameraPreparation<String>(1)
        val parent=kotlinx.coroutines.Job()
        val scope=kotlinx.coroutines.CoroutineScope(coroutineContext + parent)
        assertTrue(pool.submit(scope,"automatic",100,1,{ throw it }) { fail() })
        parent.cancel()
        parent.join()
        assertTrue(pool.drained())
        assertTrue(pool.submit(this,"manual",101,1,{ throw it }) { })
    }

    @Test fun cancellationDoesNotMeanTheLastHeaderWorkerHasDrained() = runBlocking<Unit> {
        val pool = ParallelCameraPreparation<String>(1)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        assertTrue(pool.drained())
        assertTrue(pool.submit(this,"headers",100L,1,{ throw it }) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                entered.complete(Unit)
                finish.await()
            }
        })
        withTimeout(2000L) { entered.await() }
        pool.clear()
        try { assertFalse(pool.drained()) } finally { finish.complete(Unit) }
        withTimeout(2000L) { while (!pool.drained()) kotlinx.coroutines.yield() }
    }

    @Test fun readySiblingFinishesBeforeBlockedLeaderAndFailureIsIsolated() = runBlocking<Unit> {
        val pool = ParallelCameraPreparation<String>()
        val slow = CompletableDeferred<Unit>()
        val fast = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val failed = CompletableDeferred<Unit>()
        val completed = mutableListOf<String>()
        fun schedule(key: String, work: suspend () -> Unit) =
            pool.submit(this,key,100L,2,{ failed.complete(Unit) },run=work)
        try {
            assertTrue(schedule("first") { started.complete(Unit); slow.await(); completed.add("first") })
            assertFalse(schedule("first") { fail() })
            assertTrue(schedule("second") { started.await(); completed.add("second"); fast.complete(Unit) })
            assertFalse(schedule("third") { fail() })
            withTimeout(2000) { fast.await() }
            assertEquals(listOf("second"),completed)
            assertFalse(schedule("second") { fail() })
            assertTrue(schedule("third") { throw IllegalStateException("Failed optional input") })
            withTimeout(2000) { failed.await() }
            assertTrue(slow.isActive)
            pool.clear()
            slow.complete(Unit)
            assertEquals(listOf("second"),completed)
        } finally { pool.clear() }
    }

    @Test fun urgentPressReplacesOnlyGuessesAndCannotResetTheAttemptBudget() = runBlocking<Unit> {
        val lanes = ParallelCameraPreparation<String>(2)
        val wait = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val picked = CompletableDeferred<Unit>()
        fun queue(key:String) = lanes.submit(this,key,100L,2,{ throw it }) {
            if (key == "guess") started.complete(Unit)
            if (key == "pressed") picked.complete(Unit)
            wait.await()
        }
        try {
            assertTrue(queue("selected"))
            assertTrue(queue("guess"))
            withTimeout(2000L) { started.await() }
            lanes.retain { it == "selected" }
            assertFalse(lanes.active("guess"))
            assertTrue(lanes.active("selected"))
            assertTrue(queue("pressed"))
            withTimeout(2000L) { picked.await() }
            lanes.retain { it == "selected" }
            assertFalse(queue("guess"))
            assertTrue(queue("last"))
            lanes.retain { it == "selected" }
            assertFalse(queue("excess"))
            assertTrue(lanes.active("selected"))
        } finally {
            wait.complete(Unit)
            lanes.clear()
        }
    }

    @Test fun readyEventsShareSpareSlotsAndColdPairsStayTogether() {
        val shot = DirectorShot(DirectorView.OVERTAKES,listOf("43","77"),100)
        val second = DirectorShot(DirectorView.PIT_EXIT,listOf("10","5"),101)
        val candidates = listOf(shot to shot.drivers,second to second.drivers)
        fun group(slots: Int, have: Set<String>, installed: Set<String> = emptySet()) =
            directorCameraBatch(candidates,slots,true,have::contains,installed::contains)
        assertEquals(listOf(shot to listOf("77")),group(2,setOf("77")))
        assertEquals(listOf(second to listOf("5")),group(2,setOf("5")))
        assertEquals(listOf(shot to shot.drivers,second to listOf("5")),group(4,setOf("43","77","5")))
        assertEquals(listOf(shot to shot.drivers),group(2,setOf("43","77","5")))
        assertEquals(listOf(shot to listOf("43")),group(1,setOf("43","77")))
        assertEquals(listOf(second to listOf("10")),group(2,setOf("77"),setOf("10")))
        assertEquals(listOf(shot to shot.drivers),group(2,emptySet()))
        assertEquals(candidates,group(4,emptySet()))
        assertEquals(listOf(shot to listOf("43")),group(1,emptySet()))
    }

    @Test fun forecastUsesTheParentContainingTheEventAndNeverJumpsPastOneGroup() {
        val now = PickerMediaWindow(5_760, 1_005_760_000L, 5_760_000, 6_490)
        val due = PickerMediaWindow(11_520, 1_011_520_000L, 5_760_000, 11_534)
        val far = PickerMediaWindow(17_280, 1_017_280_000L, 5_760_000, 17_300)
        val earlier = now.copy(queueBoundaryMs = 9_600)
        assertEquals(earlier, forecastParent(now, earlier))
        assertEquals(due, forecastParent(now, due))
        assertEquals(due, forecastParent(due, due))
        assertNull(forecastParent(now, far))
        assertNull(forecastParent(due, now))
        assertNull(forecastParent(now, due.copy(durationUs = 4_000_000)))
        assertNull(forecastParent(now, due.copy(programmeStartUs = due.programmeStartUs + 1)))
        assertNull(forecastParent(now, due.copy(positionMs = due.positionMs - 1)))
        assertNull(forecastParent(now, null))
        assertNull(forecastParent(null, due))
        assertNull(forecastParent(now, due.copy(positionMs = Long.MAX_VALUE)))
        assertEquals(now, forecastCutParent(now, now, earlier))
        assertEquals(due, forecastCutParent(now, now, due))
        assertEquals(due, forecastCutParent(now, due, far))
        assertNull(forecastCutParent(now, far, far))
    }

    @Test fun recheckRetainsExactParentOrOneSuccessorOnly() {
        val first = PickerMediaWindow(0,1000,2_000_000,480)
        val otherCut = first.copy(queueBoundaryMs=1440)
        val successor = PickerMediaWindow(2000,2_001_000,2_000_000)
        assertEquals(otherCut,nextWarmParent(first,otherCut))
        assertEquals(successor,nextWarmParent(first,successor))
        assertNull(nextWarmParent(first,successor.copy(durationUs=5)))
        assertNull(nextWarmParent(first,successor.copy(programmeStartUs=4_001_000)))
        assertNull(nextWarmParent(successor,first))
        assertNull(nextWarmParent(first,null))
    }

    @Test fun idleRecoveryRampOnlyAllowsRequestedMetadataAfterHealthySample() {
        val recovery = CameraRecovery()
        recovery.sample(1000L,"PRESENTATION",CameraLevel.MOVING)
        assertFalse(recovery.canReadRequestedMetadata())
        assertEquals(CameraLevel.OFF,recovery.sample(1100L,null,CameraLevel.MOVING))
        assertTrue(recovery.canReadRequestedMetadata())
        for (reason in listOf("AUDIO","CPU","IDENTITY","RESOURCE","RESERVE")) {
            recovery.sample(1200L,reason,CameraLevel.MOVING)
            recovery.sample(1300L,null,CameraLevel.MOVING)
            assertFalse(recovery.canReadRequestedMetadata())
        }
    }

    @Test fun temporaryReserveContractionKeepsOnlyCommittedCurrentCamera() {
        val camera = PickerPredecode(1,2)
        assertFalse(camera.keepCommitted(3612,true))
        camera.arm(100,2)
        assertTrue(camera.keepCommitted(3612,true))
        assertFalse(camera.keepCommitted(3612,false))
        camera.installed(100,3)
        assertTrue(camera.keepCommitted(3612,true))
        assertFalse(camera.keepCommitted(1,true))
        assertFalse(camera.mayReveal(4))
        camera.observe(101)
        assertFalse(camera.mayReveal(5))
        assertTrue(camera.accept(6,true))
        assertTrue(camera.mayReveal(6))
        camera.abandon()
        assertFalse(camera.keepCommitted(3612,true))
        assertFalse(camera.mayReveal(7))
    }
}
