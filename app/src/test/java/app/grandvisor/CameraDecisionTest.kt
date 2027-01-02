package app.grandvisor

import app.grandvisor.tiled.ArchiveStartupClock
import app.grandvisor.CameraPlaybackOwner.CLEAR_ATLAS
import app.grandvisor.CameraPlaybackOwner.GOOGLE_CAST
import app.grandvisor.CameraPlaybackOwner.GRANDVISOR_CAST
import app.grandvisor.CameraPlaybackOwner.OTHER
import app.grandvisor.CameraPlaybackOwner.PROTECTED_ATLAS
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CameraDecisionTest {
    @Test fun ownershipHandoffRetiresOnlyRequestsOnTheDepartingOutput() {
        for (local in listOf(CameraPlaybackOwner.CLEAR_ATLAS, CameraPlaybackOwner.PROTECTED_ATLAS)) {
            val decisions = CameraDecision { _, _ -> -1 }
            val now = System.nanoTime() - 1_000_000L
            assertTrue(decisions.begin(11,7,now,3,2,local))
            val request = requireNotNull(decisions.current(11,7))
            assertNull(decisions.retireDepartingOutput(remote = true))
            assertTrue(request.current())
            assertSame(request,decisions.retireDepartingOutput(remote = false))
            assertFalse(request.current())
        }
        for (route in listOf(CameraPlaybackOwner.GRANDVISOR_CAST, CameraPlaybackOwner.GOOGLE_CAST)) {
            val decisions = CameraDecision { _, _ -> -1 }
            val now = System.nanoTime() - 1_000_000L
            assertTrue(decisions.begin(11,7,now,3,2,route))
            val request = requireNotNull(decisions.current(11,7))
            assertNull(decisions.retireDepartingOutput(remote = false))
            assertTrue(request.current())
            assertSame(request,decisions.retireDepartingOutput(remote = true))
            assertFalse(request.current())
        }
    }

    @Test fun rollingAcquisitionRetainsTheActualProgrammeAndOriginalRequestedCameras() {
        val selected = List(8) { "lane-$it" }
        val installed = selected.filterIndexed { lane, _ -> lane !in setOf(2, 6, 7) }
        val decision = CameraDecision { _, _ -> -1 }
        assertTrue(decision.begin(77, 8, System.nanoTime(), 3, 196L, PROTECTED_ATLAS))
        val edit = requireNotNull(decision.current(77, 8))
        assertEquals(setOf(2, 5, 6), CameraDemand.rollingEditPrerequisites(installed, selected, "lane-5", edit))
        assertEquals(setOf(2, 5, 6), CameraDemand.rollingEditPrerequisites(installed, selected, "lane-5", edit))
        assertTrue(CameraDemand.rollingEditPrerequisites(installed, selected, "lane-4", edit).isEmpty())
        assertTrue(CameraDemand.rollingEditPrerequisites(installed, selected.reversed(), "lane-5", edit).isEmpty())
        assertNotNull(edit.planRollingCut(10, 1_109, 1_000, 300))
        assertNull(edit.rollingReadMask(8, 5))
        decision.invalidate()
        assertNull(edit.rollingReadMask(8, 5))
    }

    @Test fun protectedCutRejectsStaleReservationsEvenWhenTheVersionRepeats() {
        for (native in listOf(false, true)) {
            val events = mutableListOf<List<Long>>()
            val decision = CameraDecision { state, event ->
                when (event[0]) {
                    1L -> {
                        state[1] = event[2]
                        state[2] = event[3]
                        state[3] = event[5]
                        state[4] = event[5] + 700_000_000L
                        if (native) 0 else -1
                    }
                    13L -> {
                        events += event.slice(5..8)
                        val relative = event[6] - event[7]
                        if (relative !in 0L until event[8]) 1 else {
                            state[24] = relative * 1000L
                            state[34]++
                            0
                        }
                    }
                    9L -> {
                        events += event.slice(10..11)
                        0
                    }
                    else -> 0
                }
            }
            assertTrue(decision.begin(77, 8, System.nanoTime(), 3, 2, PROTECTED_ATLAS))
            val edit = requireNotNull(decision.current(77, 8))
            assertNull(edit.planRollingCut(8, 1_300, 1_000, 300))
            val old = requireNotNull(edit.planRollingCut(8, 1_109, 1_000, 300))
            assertEquals(109L, old.windowPositionMs)
            assertNull(edit.planRollingCut(8, 1_109, 1_110, 300))
            val current = requireNotNull(edit.planRollingCut(8, 1_109, 1_020, 280))
            assertEquals(89L, current.windowPositionMs)
            assertFalse(edit.ownsRollingCut(null, 8))
            assertFalse(edit.ownsRollingCut(old, 8))
            assertFalse(edit.ownsRollingCut(current, 9))
            assertTrue(edit.ownsRollingCut(current, 8))
            assertFalse(edit.stageRollingRevision(10, old, 8))
            assertFalse(edit.stageRollingRevision(10, current, 9))
            assertFalse(edit.stageRevision(10, remote = false))
            assertTrue(edit.stageRollingRevision(10, current, 8))
            assertFalse(edit.ownsRollingCut(current, 8))
            if (native) {
                assertEquals(listOf(8L, 1_109L, 1_020L, 280L), events[3])
                assertEquals(listOf(8L, 2L), events.last())
            }
            assertTrue(edit.finishRevision(10, remote = false, observedNs = System.nanoTime()))
            assertNull(edit.planRollingCut(8, 1_109, 1_000, 300))
            assertFalse(edit.stageRollingRevision(11, current, 8))
        }
    }

    @Test fun supersedingProtectedRequestRevokesItsReservedCutBeforeInstall() {
        val decision = CameraDecision { _, _ -> -1 }
        assertTrue(decision.begin(77, 8, System.nanoTime(), 2, 2, PROTECTED_ATLAS))
        val director = requireNotNull(decision.current(77, 8))
        val previousCut = requireNotNull(director.planRollingCut(8, 1_109, 1_000, 300))
        assertTrue(decision.begin(77, 8, System.nanoTime(), 3, 2, PROTECTED_ATLAS))
        val manual = requireNotNull(decision.current(77, 8))
        val manualCut = requireNotNull(manual.planRollingCut(8, 1_109, 1_000, 300))
        assertFalse(director.ownsRollingCut(previousCut, 8))
        assertFalse(manual.ownsRollingCut(previousCut, 8))
        assertTrue(manual.ownsRollingCut(manualCut, 8))
    }

    @Test fun onlyAnUnstagedProtectedOwnerCanRetireItsRequest() {
        val decision = CameraDecision { _, _ -> -1 }
        fun begin(route: CameraPlaybackOwner) = decision.begin(77, 8, System.nanoTime(), 3, 2, route)
        assertTrue(begin(PROTECTED_ATLAS))
        val rejected = requireNotNull(decision.current(77, 8))
        assertTrue(rejected.retireUnstagedProtectedEdit())
        assertFalse(rejected.current())
        assertTrue(begin(PROTECTED_ATLAS))
        val staged = requireNotNull(decision.current(77, 8))
        val cut = requireNotNull(staged.planRollingCut(8, 1_109, 1_000, 300))
        assertFalse(rejected.retireUnstagedProtectedEdit())
        assertTrue(staged.stageRollingRevision(10, cut, 8))
        assertFalse(staged.retireUnstagedProtectedEdit())
        assertTrue(staged.current())
        assertTrue(begin(CLEAR_ATLAS))
        val clear = requireNotNull(decision.current(77, 8))
        assertFalse(clear.retireUnstagedProtectedEdit())
        assertTrue(clear.current())
    }

    @Test fun supersedingAnAutomaticProtectedReadRetiresOnlyItsPendingCapture() = kotlinx.coroutines.runBlocking<Unit> {
        val decision = CameraDecision { _, _ -> -1 }
        fun begin(priority: Int) = decision.begin(77, 8, System.nanoTime(), priority, 2, PROTECTED_ATLAS)
        assertTrue(begin(2))
        val director = requireNotNull(decision.current(77, 8))
        val opened = CompletableDeferred<Unit>()
        val response = CountDownLatch(1)
        var closed = false
        val stale = async {
            runCatching {
                director.readWhileCurrent<Unit> {
                    try {
                        runInterruptible(Dispatchers.IO) {
                            opened.complete(Unit)
                            response.await()
                        }
                    } finally { closed = true }
                }
            }
        }
        withTimeout(2_000L) { opened.await() }
        assertTrue(begin(3))
        val manual = requireNotNull(decision.current(77, 8))
        assertTrue(withTimeout(2_000L) { stale.await() }.exceptionOrNull() is CancellationException)
        assertTrue(closed)
        assertTrue(manual.current())
        assertEquals("prepared", manual.readWhileCurrent { "prepared" })
        assertTrue(manual.current())
        val refused = runCatching { director.readWhileCurrent { fail("Retired request opened a read") } }
        assertTrue(refused.exceptionOrNull() is CancellationException)
    }

    @Test fun replacingDirectorIntentWakesOnlyTheRetiredRequest() = kotlinx.coroutines.runBlocking {
        val decision = CameraDecision { _,_ -> -1 }
        fun begin(priority: Int) = decision.begin(77,8,System.nanoTime(),priority,2,GRANDVISOR_CAST)
        assertTrue(begin(2))
        val director = requireNotNull(decision.current(77,8))
        val retired = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            director.awaitRetirement()
            director.current()
        }
        assertFalse(retired.isCompleted)
        assertTrue(begin(3))
        assertFalse(retired.await())
        val manual = requireNotNull(decision.current(77,8))
        assertTrue(manual.current())
        assertFalse(begin(2))
        assertTrue(manual.current())
    }

    @Test fun obsoleteLayoutCannotRetireAnotherLayoutOrAZeroLaneCameraEdit() {
        for (route in CameraPlaybackOwner.entries.filter { it != OTHER }) {
            val decision = CameraDecision { _,_ -> -1 }
            fun layout() = decision.begin(77,8,System.nanoTime(),2,0L,route,layoutOnly=true)
            assertTrue(layout())
            val obsolete = requireNotNull(decision.current(77,8))
            assertTrue(layout())
            val replacement = requireNotNull(decision.current(77,8))
            obsolete.retireLayout()
            assertTrue(replacement.current())
            replacement.retireLayout()
            assertNull(decision.current(77,8))
            assertTrue(layout())
            val completed = requireNotNull(decision.current(77,8))
            assertTrue(completed.stageRevision(3,route.remote))
            assertTrue(completed.finishRevision(3,route.remote, System.nanoTime()))
            assertNull(decision.current(77,8))
            for (priority in 2..3) {
                assertTrue(layout())
                val pending = requireNotNull(decision.current(77,8))
                assertTrue(decision.begin(77,8,System.nanoTime(),priority,0L,route))
                val camera = requireNotNull(decision.current(77,8))
                pending.retireLayout()
                camera.retireLayout()
                assertFalse(layout())
                assertTrue(camera.current())
                decision.invalidate()
            }
        }
    }

    @Test fun revisionTimeoutReleasesOnlyTheBoundLocalOrReceiverPublication() {
        for (route in CameraPlaybackOwner.entries.filter { it != OTHER }) {
            val decision = CameraDecision { _, _ -> -1 }
            val remote = route.remote
            assertTrue(decision.begin(77, 8, System.nanoTime(), 3, 2L, route))
            val edit = requireNotNull(decision.current(77, 8))
            assertFalse(edit.stageRevision(1, !remote))
            assertTrue(edit.stageRevision(1, remote))
            assertFalse(edit.stageRevision(1, remote))
            assertTrue(edit.stageRevision(2, remote))
            assertFalse(edit.retireRevision(1, remote))
            assertFalse(edit.retireRevision(2, !remote))
            assertFalse(edit.finishRevision(1, remote, System.nanoTime()))
            assertTrue(edit.current())
            assertTrue(edit.retireRevision(2, remote))
            assertNull(decision.current(77, 8))
            assertTrue(decision.begin(77, 8, System.nanoTime(), 2, 0L, route, layoutOnly = true))
            assertFalse(edit.retireRevision(2, remote))
            assertNotNull(decision.current(77, 8))
        }
    }

    @Test fun connectingACastDeviceDoesNotTakeTheInstalledAtlasFromTheSender() {
        assertEquals(CLEAR_ATLAS, CameraPlaybackOwner.resolve(false, true, false, false, true))
        assertEquals(PROTECTED_ATLAS, CameraPlaybackOwner.resolve(false, true, true, true, true))
        assertEquals(GRANDVISOR_CAST, CameraPlaybackOwner.resolve(true, true, true, true, true))
        assertEquals(GOOGLE_CAST, CameraPlaybackOwner.resolve(true, true, false, false, true))
        assertEquals(OTHER, CameraPlaybackOwner.resolve(true, false, false, false, true))
    }

    @Test fun revisionPublicationSendsExactOwnershipAndObservationTimesToRust() {
        for (route in listOf(CLEAR_ATLAS, PROTECTED_ATLAS, GRANDVISOR_CAST, GOOGLE_CAST)) {
            val revisions = mutableListOf<List<Long>>()
            val d = CameraDecision { state, event ->
                when (event[0]) {
                    1L -> {
                        assertEquals(route.wire, event[10])
                        state[1] = event[2]
                        state[2] = event[3]
                        state[3] = event[5]
                        state[4] = event[5] + 700_000_000L
                    }
                    9L, 10L -> revisions += event.slice(5..9)
                }
                0
            }
            assertTrue(d.begin(77, 8, System.nanoTime(), 3, 2, route))
            val edit = requireNotNull(d.current(77, 8))
            assertFalse(edit.stageRevision(6, !route.remote))
            val staged = System.nanoTime()
            assertTrue(edit.stageRevision(6, route.remote, staged))
            assertFalse(edit.finishRevision(6, route.remote, staged - 1L))
            assertFalse(edit.finishRevision(6, route.remote, System.nanoTime() + 1_000_000_000L))
            val observed = System.nanoTime()
            assertFalse(edit.finishRevision(6, !route.remote, observed))
            assertTrue(edit.finishRevision(6, route.remote, observed))
            assertEquals(listOf(staged,observed).map { listOf(route.wire, 6L, 77L, 2L, it) }, revisions)
            assertEquals(true,d.lastTerminal?.submitted)
        }
    }

    @Test fun protectedAndReceiverRequestsCannotClaimTheClearVideoQueue() {
        for (route in listOf(PROTECTED_ATLAS, GRANDVISOR_CAST, GOOGLE_CAST, OTHER)) {
            val d = CameraDecision { _, _ -> -1 }
            assertTrue(d.begin(77, 8, System.nanoTime(), 3, 2, route))
            val snapshot = requireNotNull(d.current(77, 8)).snapshot(8, true, 1, 0, false)
            assertNull(snapshot.acquire(10, clock, 1_000_000, 2_000_000, 1, 0, 60, true))
            assertNull(snapshot.plan(clock, 0, 2_000_000, 1, true, 0) { _, _ -> error("Wrong owner") })
            assertNull(snapshot.armVerified(10, 1_800_000, 2_000_000, clock,
                listOf(CameraDecision.LaneReceipt(true, false, 1024)), null))
        }
    }

    @Test fun verifiedHandoffReplansEarlierParentWithoutLosingLaneOriginsOrRenewingIntent() {
        for (priority in 2..3) {
            val receipts=mutableListOf<List<Long>>()
            val d=CameraDecision { state,event ->
                when(event[0]) {
                    1L -> {
                        state[1]=event[2]; state[2]=event[3]; state[3]=event[5]
                        state[4]=event[5]+700_000_000L
                    }
                    3L -> {
                        if (state[14]!=event[5]) state.fill(0L,33,43)
                        state[6]++; state[14]=event[5]; state[5]=2
                        state[7]=if (event[19]>0) event[20] else -1L
                    }
                    4L -> {
                        receipts.add(event.slice(7..9))
                        state[33+event[7].toInt()]=event[8]
                    }
                    5L -> state[5]=event[7]+2
                }
                0
            }
            val start=System.nanoTime()
            assertTrue(d.begin(77,8,start,priority,6,CLEAR_ATLAS))
            val edit=requireNotNull(d.current(77,8))
            val shot=edit.snapshot(8,true,1,0,false)
            val retained=requireNotNull(shot.acquire(10,clock,1_800_000,2_000_000,1,0,90,true))
            val original=requireNotNull(shot.acquire(11,clock,2_000_000,3_000_000,1,0,90,true))
            val lanes=listOf(CameraDecision.LaneReceipt(true,false,256),
                CameraDecision.LaneReceipt(false,true,512),CameraDecision.LaneReceipt(false,false,1024))
            fun arm(proof:List<CameraDecision.LaneReceipt>?, parent:CameraDecision.Transfer?=null)=
                shot.armVerified(10,1_800_000,2_000_000,clock,proof,parent)
            assertNull(arm(lanes,original)) // group 11 cannot authenticate group 10
            assertNull(arm(null))
            assertNull(arm(null,retained)) // a superseded prefix has no independent parent proof
            assertNull(arm(lanes.dropLast(1)))
            assertNull(arm(lanes+CameraDecision.LaneReceipt(true,false,0)))
            val earlier=requireNotNull(arm(lanes,retained))
            assertTrue(earlier.ownsArmForPublication())
            assertFalse(retained.ownsArmForPublication())
            assertFalse(retained.received(0,true,false,256))
            assertFalse(retained.submitted(1_800_000))
            assertFalse(original.submitted(2_000_000))
            assertNull(arm(lanes.reversed(),earlier))
            val retry=requireNotNull(arm(lanes,earlier))
            assertFalse(earlier.ownsArmForPublication())
            assertTrue(retry.ownsArmForPublication())
            assertFalse(earlier.submitted(1_800_000))
            assertFalse(retry.submitted(1_900_000))
            assertEquals(listOf(listOf(0L,2L,256L),listOf(1L,3L,512L),listOf(2L,1L,1024L)),receipts)
            assertEquals(start+700_000_000L,edit.deadline)
            assertTrue(retry.submitted(1_800_000))
            assertFalse(retry.ownsArmForPublication())
            d.invalidate()
            assertNull(arm(lanes))
            assertTrue(d.begin(77,8,System.nanoTime(),priority,6,CLEAR_ATLAS))
            val replacement=requireNotNull(d.current(77,8)).snapshot(8,true,1,0,false)
            assertNull(replacement.armVerified(10,1_800_000,2_000_000,clock,lanes,retained))
        }
    }

    @Test fun concurrentProgrammeReadNeverAdmitsASecondCameraWorker() {
        fun slots(reads:Int, reserve:Long=12000, constrained:Boolean=false, thermal:Int=2) =
            CameraDemand.foregroundLimit(3,reserve,reads,constrained,thermal)
        assertEquals(3,slots(0))
        assertEquals(1,slots(1))
        assertEquals(0,slots(2))
        assertEquals(0,slots(1,11999))
        assertEquals(0,slots(1,constrained=true))
        assertEquals(0,slots(1,thermal=3))
        assertEquals(0,CameraDemand.foregroundLimit(0,12000,1,false,1))
    }

    private val owner=CameraDecision()
    private val request=owner.run { begin(77,8,1_000_000L,2,route=CLEAR_ATLAS); requireNotNull(current(77,8)) }
    private val snapshot=request.snapshot(8,true,1,0,false)
    private val clock=ArchiveStartupClock(1000,1f,true,true,
        queuedCutsUs=listOf(2_000_000L,1_100_000L,1_800_000L,1_800_000L),
        queuedParentsUs=listOf(1_500_000L),reservedThroughUs=1_200_000L,
        rendererReadUs=1_450_000L,programmeBufferMs=10000)
    private fun reply(input:LongArray,out:LongArray):Int {
        longArrayOf(input[1],input[2],input[3],input[8],input[10],input[19],1_800_000L,64).copyInto(out)
        return 0
    }
    @Test fun sameParentRetryRejectsLateCompletionAndKeepsOriginalDeadline() {
        val operations=mutableListOf<Long>()
        val production=CameraDecision { state,event ->
            operations.add(event[0])
            when (event[0]) {
                1L -> {
                    state[1]=event[2]; state[2]=event[3]; state[3]=event[5]
                    state[4]=event[5]+700_000_000
                }
                3L -> { state[6]++; state[14]=event[5] }
                4L,5L,8L -> {
                    assertEquals(state[6],event[6])
                    assertEquals(10L,event[5])
                }
            }
            0
        }
        production.begin(77,8,100L,3,route=CLEAR_ATLAS)
        val edit=requireNotNull(production.current(77,8))
        val shot=edit.snapshot(8,true,1,0,false)
        fun start()=requireNotNull(shot.acquire(10,clock,1_000_000,2_000_000,1,0,60,true))
        val old=start()
        val live=start()
        assertFalse(old.staged())
        assertTrue(live.received(1,false,true,4096))
        assertTrue(live.usable())
        assertTrue(live.staged())
        assertTrue(live.submitted(1_800_000))
        assertEquals(700_000_100L,edit.deadline)
        production.invalidate()
        assertFalse(live.submitted(1_900_000))
        assertNull(shot.acquire(10,clock,1_000_000,2_000_000,1,0,60,true))
        assertEquals(listOf(1L,2L,3L,2L,3L,4L,5L,5L,8L,7L),operations)
    }

    @Test fun lateArmCannotCommitANewerPlanForTheSameGroup() {
        val d = CameraDecision { state, event ->
            when (event[0]) {
                1L -> {
                    state[1]=event[2]; state[2]=event[3]; state[3]=event[5]
                    state[4]=event[5]+700_000_000L
                }
                3L -> { state[6]++; state[14]=event[5] }
            }
            0
        }
        assertTrue(d.begin(77, 8, System.nanoTime(), 3, 2, CLEAR_ATLAS))
        val request = requireNotNull(d.current(77, 8))
        val snapshot = request.snapshot(8, true, 1, 0, false)
        fun arm() = requireNotNull(snapshot.acquire(10, clock, 1_000_000, 2_000_000, 1, 0, 60, true)).also {
            assertTrue(it.received(1, false, false, 8192))
            assertTrue(it.usable())
            assertTrue(it.staged())
        }
        val old = arm()
        val current = arm()
        assertFalse(old.submitted(1_800_000))
        assertFalse(request.awaitingMotion())
        assertTrue(current.submitted(1_800_000))
        assertTrue(request.awaitingMotion())
    }

    @Test fun manualOwnerSurvivesDirectorAndSubmissionCannotCertifyPhysicalOutput() {
        val ops=mutableListOf<Long>()
        val d=CameraDecision { state,event ->
            ops.add(event[0])
            when(event[0]) {
                1L -> {
                    state[1]=event[2]; state[2]=event[3]; state[3]=event[5]
                    state[4]=event[5]+700_000_000L
                }
                3L -> {state[6]++; state[14]=event[5]}
                6L -> {
                    assertEquals(2L,event[7])
                    assertEquals(0L,event[8])
                    assertEquals(0L,event[9])
                }
            }
            0
        }
        val signal=System.nanoTime()
        assertTrue(d.begin(77,8,signal,3,2,CLEAR_ATLAS))
        val manual=requireNotNull(d.current(77,8))
        assertTrue(d.higherPriorityPending(77,8,2,manual.deadline-1))
        assertFalse(d.higherPriorityPending(77,8,2,manual.deadline))
        assertFalse(d.higherPriorityPending(77,9,2,signal))
        assertFalse(d.higherPriorityPending(77,8,3,signal))
        assertFalse(d.begin(77,8,signal,2,4,CLEAR_ATLAS))
        assertSame(manual,d.current(77,8))
        assertFalse(manual.awaitingMotion())
        assertFalse(manual.finishSubmission(signal,signal+1))
        val transfer=requireNotNull(manual.snapshot(8,true,1,0,false)
            .acquire(10,clock,1_000_000,2_000_000,1,0,60,true))
        assertTrue(transfer.received(1,false,false,8192))
        assertTrue(transfer.usable())
        assertTrue(transfer.staged())
        assertTrue(transfer.submitted(1_800_000))
        assertTrue(manual.awaitingMotion())
        assertFalse(manual.finishSubmission(signal,signal))
        assertFalse(manual.matchedLocalFrames)
        assertTrue(manual.finishSubmission(signal,System.nanoTime()))
        assertTrue(manual.matchedLocalFrames)
        assertFalse(manual.finishSubmission(signal,System.nanoTime()))
        assertFalse(manual.awaitingMotion())
        assertNull(d.current(77,8))
        assertEquals(listOf(1L,2L,3L,4L,5L,5L,8L,6L),ops)
        assertTrue(d.begin(77,8,signal,2,4,CLEAR_ATLAS))
    }

    @Test fun refusedReplacementKeepsActiveTransferAndRetirementSnapshot() {
        var refuse=false
        val d=CameraDecision { row,event ->
            if (event[0]==1L && refuse) 3 else {
                if (event[0]==1L) {
                    row[1]=event[2]; row[2]=event[3]; row[3]=event[5]
                    row[4]=event[5]+700_000_000L
                } else if (event[0]==7L) row[11]=-2
                0
            }
        }
        val now=System.nanoTime()
        assertTrue(d.begin(1,2,now,3))
        val original=requireNotNull(d.current(1,2))
        refuse=true
        assertFalse(d.begin(1,2,now,3))
        assertTrue(original.current())
        assertNull(d.lastTerminal)
        refuse=false
        assertFalse(d.begin(1,2,now,3,1024))
        assertTrue(d.begin(1,2,now,3))
        assertFalse(original.current())
        assertEquals(original.id,d.lastTerminal?.intent)
        assertEquals(-2L,d.lastTerminal?.verdict)
    }

    @Test fun liveProofExcludesReservedReadAndAdjacentParent() {
        repeat(2) {
            val plan=snapshot.plan(clock,1_000_000,2_000_000,1,false,60) { input,out ->
                assertArrayEquals(longArrayOf(1_800_000),input.drop(24).toLongArray())
                assertEquals(701_000_000L,input[8])
                assertEquals(410L,input[22])
                reply(input,out)
            }
            assertEquals(CameraDecision.Result(4,1_800_000,64),plan)
        }
    }
    @Test fun outOfOrderParentsAndCutsRetainEarliest28UniqueEntries() {
        val times=(0L..100L).map { 1_800_000L+it*1000 }
        val mixed=clock.copy(queuedParentsUs=times.reversed(),queuedCutsUs=times)
        val plan=snapshot.plan(mixed,0,2_000_000,1,true,0) { input,out ->
            assertArrayEquals(times.take(28).toLongArray(),input.drop(24).toLongArray())
            reply(input,out)
        }
        assertEquals(1_800_000L,plan?.entryUs)
    }

    @Test fun sharedQueueMatchesSortedUnionAcrossCapacityAndNativePlan() {
        // Fill the prefix with late parents. Earlier cuts have to displace
        // them even after the buffer is full. Include cross-queue duplicates.
        for (size in listOf(0,1,27,28,29,4096)) {
            val parents=List(size) { 1_900_000L-it }
            val cuts=List(size) { 1_800_000L+it%35 } + parents.take(5)
            val expected=(parents+cuts).distinct().sorted().take(28).toLongArray()
            val mixed=clock.copy(queuedParentsUs=parents,queuedCutsUs=cuts)
            assertArrayEquals(expected,cameraEntryTimes(mixed,1_000_000,2_000_000))
            assertArrayEquals(expected,cameraEntryTimes(
                mixed.copy(queuedParentsUs=cuts,queuedCutsUs=parents),1_000_000,2_000_000))
            val plan=snapshot.plan(mixed,1_000_000,2_000_000,1,true,0) { input,out ->
                assertArrayEquals(expected,input.copyOfRange(24,input.size))
                reply(input,out)
                out[6]=expected.firstOrNull() ?: -1L
                0
            }
            assertEquals(expected.firstOrNull() ?: -1L,requireNotNull(plan).entryUs)
        }
    }

    @Test fun sharedQueueHonoursHalfOpenIntervalReservationsAndStrictReadMargin() {
        val mixed=clock.copy(queuedParentsUs=listOf(1_510_000L,1_510_001L,1_510_002L),
            queuedCutsUs=listOf(1_510_003L,1_510_001L,1_510_000L))
        assertArrayEquals(longArrayOf(1_510_001L,1_510_002L),cameraEntryTimes(mixed,0,1_510_003L))
        assertArrayEquals(longArrayOf(1_510_002L),cameraEntryTimes(
            mixed.copy(reservedThroughUs=1_510_001L),0,1_510_003L))
        assertArrayEquals(longArrayOf(1_510_002L),cameraEntryTimes(mixed,1_510_002L,1_510_003L))
        assertTrue(cameraEntryTimes(mixed,1_510_002L,1_510_002L).isEmpty())
    }

    @Test fun earlyUnreadCutsCannotCrowdOutTheFirstReachableEntry() {
        val early=List(50) { 1_510_001L + it*1_000L }
        val mixed=clock.copy(queuedParentsUs=early,queuedCutsUs=listOf(1_800_000L,1_700_000L))
        val result=snapshot.plan(mixed,0,2_000_000,1,false,350) { input,out ->
            assertArrayEquals(longArrayOf(1_800_000L),input.copyOfRange(24,input.size))
            reply(input,out)
        }
        assertEquals(1_800_000L,result?.entryUs)
        assertTrue(cameraEntryTimes(mixed,0,2_000_000,400,2000).isEmpty())
        assertTrue(cameraEntryTimes(mixed.copy(positionMs=Long.MAX_VALUE),0,Long.MAX_VALUE,400,2000).isEmpty())
    }

    @Test fun shadowDeadlineUsesTheSameFirstChoiceAsProduction() {
        assertEquals(100L,CameraCoordinator.pickerSignal(100L,300L,400L))
        assertEquals(300L,CameraCoordinator.pickerSignal(350L,300L,400L))
        assertEquals(100L,CameraCoordinator.pickerSignal(100L,null,400L))
        assertNull(CameraCoordinator.pickerSignal(null,null,400L))
    }

    @Test fun staleReturnAndSeekAreRejectedWithoutReissuing() {
        assertNull(owner.current(77,9))
        assertNull(snapshot.plan(clock,0,2_000_000,1,true,0) { input,out ->
            owner.begin(77,8,2_000_000L,3)
            reply(input,out)
        })
        assertNull(snapshot.plan(clock,0,2_000_000,1,true,0) { _,_ -> error("stale") })
    }
    @Test fun unauthorisedOrWrongEpochCannotEnter() {
        for (s in listOf(request.snapshot(9,true,1,0,false),request.snapshot(8,false,1,0,false)))
            assertNull(s.plan(clock,0,2_000_000,1,true,0) { _,_ -> error("unexpected call") })
    }
    @Test fun invalidResultOrLibraryAbsenceCannotSelectAnEntry() {
        assertNull(snapshot.plan(clock,0,2_000_000,1,false,0) { _,_ -> throw UnsatisfiedLinkError() })
        for (index in 0..6) assertNull(snapshot.plan(clock,0,2_000_000,1,false,0) { input,out ->
            reply(input,out)
            out[index]++
            0
        })
    }
}
