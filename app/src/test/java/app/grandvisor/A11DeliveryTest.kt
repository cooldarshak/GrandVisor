package app.grandvisor

import app.grandvisor.tiled.PrebuiltCameraCut
import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class A11DeliveryTest {
    @Test fun firstSubmissionOfNewClockCannotEnterOldReport() {
        val evidence=A7SessionEvidence()
        val log=mutableListOf<String>()
        val initial=A7SessionEvidence.Sample(100,1,Any(),Any(),Any(),0,0,0,0,0,0,1,false,true,true,false)
        evidence.observe(initial,log::add)
        evidence.observe(initial.copy(clock=2,now=200,submittedOnly=true),log::add)
        assertTrue(log.single { "reason=NEW_EPOCH" in it }.contains("submittedOnly=0 "))
        assertTrue(log.last().contains("submittedOnly=1 "))
    }

    @Test fun externalFloorCannotOverrideExplicitOrInheritedLowCaps() {
        for (quality in VideoQuality.values()) {
            assertEquals(0,CameraReadPolicy.externalFloor(false,quality))
            val floor=CameraReadPolicy.externalFloor(true,quality)
            assertTrue(floor<=quality.maxHeight)
            assertEquals(if (quality.targetHeight in 1..719) 0 else 720,floor)
        }
    }

    @Test fun recoveryCannotResizeProgrammeOrAnotherOnboard() {
        val before=mapOf("main" to (1920 to 1080),"a" to (640 to 360),"b" to (960 to 540))
        val after=before+("a" to (960 to 540))
        fun valid(sizes:Map<String,Pair<Int,Int>>)=CameraDemand.preservesOtherSources(before,sizes,setOf("a"))
        assertTrue(valid(after))
        assertFalse(valid(after+("main" to (1280 to 720))))
        assertFalse(valid(after+("b" to (640 to 360))))
        assertFalse(valid(after-"b"))
        assertFalse(CameraDemand.preservesOtherSources(null,after,setOf("a")))
    }

    @Test fun foregroundDemandProtectsLowReserveAndConstrainedDevices() {
        assertEquals(0,CameraDemand.requestedSlots(3999,false,0))
        assertEquals(1,CameraDemand.requestedSlots(4000,false,0))
        assertEquals(0,CameraDemand.requestedSlots(4000,false,1))
        assertEquals(0,CameraDemand.requestedSlots(4000,true,0))
        assertEquals(1,CameraDemand.requestedSlots(12000,true,0))
        assertEquals(2,CameraDemand.requestedSlots(12000,false,1))
    }

    @Test fun longLeadPollsAdditionalOutputWithinExistingCodecBound() {
        assertEquals(12,RecoveryPictures.reserveTarget(315000,8))
        assertEquals(13,RecoveryPictures.reserveTarget(373170,8))
        assertEquals(15,RecoveryPictures.reserveTarget(565410,10))
        assertEquals(15,RecoveryPictures.reserveTarget(Long.MAX_VALUE,null))
    }
    @Test fun failedSuccessorDoesNotDestroyUsableCutAndRevocationWinsBinding() {
        val disposed=mutableListOf<Long>()
        val store=PrebuiltCameraCut({ 1L }) { disposed.add(it) }
        val key=PrebuiltCameraCut.Window(2,"network",100,20,1)
        val lane=Any()
        var releases=0
        fun build(id: Long) = Triple(id,listOf(PrebuiltCameraCut.Input(byteArrayOf(1),lane,10000)),AutoCloseable { releases++ })
        assertTrue(store.prepare(key){build(1)})
        val other=key.copy(startUs=120)
        assertFalse(store.prepare(other){null})
        assertTrue(store.contains(key))
        assertTrue(store.prepare(other){build(2)})
        assertTrue(store.contains(key))
        var miss:PrebuiltCameraCut.Miss?=null
        assertEquals(0L,store.adopt(key.copy(incumbents=2),listOf(lane),{miss=it}){true})
        assertEquals(PrebuiltCameraCut.Miss.SHAPE,miss)
        assertEquals(1L,store.adopt(key,listOf(lane)){true})
        assertEquals(0L,store.adopt(other,listOf(lane)){store.clear();true})
        store.clear()
        assertEquals(listOf(2L),disposed)
        assertEquals(2,releases)
    }
    @Test fun subscribersShareOnlyAnIdenticalTransfer() = runBlocking<Unit> {
        val broker=CameraInputBroker()
        val key=CameraRequest(1,Channel("Driver",1,racingNumber=77),true,1,2,3,4,"net","scope","private",540,55,22)
        val gate=CompletableDeferred<Unit>()
        var starts=0
        assertTrue(broker.submit(this,key,100,2,{throw it}){ starts++; gate.await() })
        yield()
        assertTrue(broker.active(key.copy(director=false)))
        assertFalse(broker.active(key.copy(height=720)))
        assertFalse(broker.active(key.copy(permission=5)))
        broker.retain { !it.director }
        assertTrue(broker.active(key.copy(director=false)))
        gate.complete(Unit)
        withTimeout(1000){while (!broker.drained()) yield()}
        assertEquals(1,starts)
    }

    @Test fun manualJoinPromotesAnExistingQueuedDirectorReadWithoutRestartingIt() = runBlocking<Unit> {
        val broker = CameraInputBroker()
        fun key(id: Int) = CameraRequest(1, Channel("Driver $id", id, racingNumber = id), true,
            1, 2, 3, 4, "net", "scope", "offer-$id", 540, 55, 22)
        val permits = List(2) { CompletableDeferred<Unit>() }
        val entered = List(2) { CompletableDeferred<Unit>() }
        val readOrder = kotlinx.coroutines.channels.Channel<Int>(2)
        try {
            for (index in permits.indices) {
                assertTrue(broker.submit(this, key(index + 1), 100L, 2, { throw it }) {
                    withContext(NonCancellable) {
                        entered[index].complete(Unit)
                        permits[index].await()
                    }
                })
            }
            withTimeout(2_000L) { entered.forEach { it.await() } }
            broker.clear()
            val earlier = key(3)
            val promoted = key(4)
            assertTrue(broker.submit(this, earlier, 101L, 2, { throw it }) { readOrder.send(3) })
            assertTrue(broker.submit(this, promoted, 102L, 2, { throw it }) { readOrder.send(4) })
            yield()
            assertTrue(broker.active(promoted.copy(director = false)))
            permits[0].complete(Unit)
            withTimeout(2_000L) {
                assertEquals(4, readOrder.receive())
                assertEquals(3, readOrder.receive())
                while (!broker.drained()) {
                    permits[1].complete(Unit)
                    yield()
                }
            }
            assertTrue(readOrder.tryReceive().isFailure)
        } finally {
            permits.forEach { it.complete(Unit) }
            broker.clear()
            readOrder.close()
        }
    }

    @Test fun selectedPrerequisitesCanBeSharedBeforeAKnownParentWithoutClaimingVideo() = runBlocking<Unit> {
        val broker = CameraInputBroker()
        val camera = CameraRequest(1,Channel("Driver",1,racingNumber=77),false,1,2,3,4,
            "net","scope","private",540,55,22)
        val known = CompletableDeferred<Unit>()
        try {
            assertTrue(broker.submit(this,camera.copy(draft=true).prerequisites(),100,1,{throw it}) { known.await() })
            assertFalse(broker.active(camera))
            assertFalse(broker.activePrerequisites(camera.copy(scope="other")))
            assertFalse(broker.activePrerequisites(camera.copy(height=720)))
            assertTrue(broker.activePrerequisites(camera))
            broker.retain { !it.draft }
            assertTrue(broker.activePrerequisites(camera))
            assertFalse(broker.active(camera))
        } finally {
            known.complete(Unit)
            withTimeout(1_000L) { while (!broker.drained()) yield() }
        }
        val body = CompletableDeferred<Unit>()
        try {
            assertTrue(broker.submit(this,camera,100,1,{throw it}) { body.await() })
            assertTrue(broker.activePrerequisites(camera.prerequisites()))
            assertFalse(broker.activePrerequisites(camera.copy(parentUs=77)))
        } finally {
            body.complete(Unit)
            withTimeout(1_000L) { while (!broker.drained()) yield() }
        }
    }

    @Test fun speculativeSchedulingRecognizesExactForegroundWorkWithoutRetainingIt() = runBlocking<Unit> {
        val broker = CameraInputBroker()
        val key = CameraRequest(1, Channel("Driver", 1, racingNumber = 77), false, 1, 2, 3, 4,
            "net", "scope", "private", 540, 55, 22)
        val started = CompletableDeferred<Unit>()
        try {
            assertTrue(broker.submit(this, key, 100, 1, { throw it }) {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            })
            withTimeout(1_000L) { started.await() }
            assertTrue(broker.coversScheduledWork(key, metadataOnly = false))
            assertTrue(broker.coversScheduledWork(key.copy(parentUs = 77), metadataOnly = true))
            assertFalse(broker.coversScheduledWork(key.copy(parentUs = 77), metadataOnly = false))
            assertFalse(broker.coversScheduledWork(key.copy(scope = "other"), metadataOnly = true))
            assertFalse(broker.coversScheduledWork(key.copy(height = 720), metadataOnly = false))
            broker.retain { false }
            withTimeout(1_000L) { while (!broker.drained()) yield() }
            assertFalse(broker.coversScheduledWork(key, metadataOnly = false))
        } finally {
            broker.clear()
        }
    }

    @Test fun dismissingPickerDoesNotCancelAppliedBodyButLastSubscriberDoes() = runBlocking<Unit> {
        val broker=CameraInputBroker()
        val draft=CameraRequest(1,Channel("Driver",1,racingNumber=77),false,1,2,3,4,
            "net","scope","private",540,55,22,draft=true)
        val applied=draft.copy(draft=false)
        val started=CompletableDeferred<Unit>()
        val cancelled=CompletableDeferred<Unit>()
        assertTrue(broker.submit(this,draft,100,1,{throw it}) {
            try { started.complete(Unit); awaitCancellation() } finally { cancelled.complete(Unit) }
        })
        withTimeout(1000) { started.await() }
        assertTrue(broker.active(applied))
        broker.retain { !it.draft }
        assertFalse(cancelled.isCompleted)
        assertTrue(broker.active(applied))
        broker.retain { it.director }
        withTimeout(1000) { cancelled.await() }
        assertFalse(broker.active(applied))
    }

    @Test fun transitionRetiresOldReadersAndLateDispatchCannotEvictTheirSuccessor() = runBlocking<Unit> {
        val original=CameraRequest(1,Channel("Driver",1,racingNumber=77),false,1,2,3,4,
            DefaultNetworkEpochReducer.Snapshot(2,true,10),"scope","private",540,55,22,draft=true)
        for (next in listOf(original.copy(display=3),original.copy(cast=4),original.copy(permission=5),
                original.copy(epoch=2),original.copy(network=DefaultNetworkEpochReducer.Snapshot(3,true,11)))) {
            val broker=CameraInputBroker()
            val entered=CompletableDeferred<Unit>()
            val retired=CompletableDeferred<Unit>()
            val fresh=CompletableDeferred<Unit>()
            try {
                assertTrue(broker.submit(this,original,100,1,{throw it}) {
                    try { entered.complete(Unit); awaitCancellation() }
                    finally { retired.complete(Unit) }
                })
                withTimeout(2000) { entered.await() }
                assertTrue(broker.active(original.copy(draft=false,director=true)))
                assertTrue(broker.submit(this,next,101,1,{throw it}) { fresh.complete(Unit); awaitCancellation() })
                withTimeout(2000) { retired.await(); fresh.await() }
                assertFalse(broker.active(original))
                assertFalse(broker.submit(this,original,102,1,{throw it}) { fail("stale dispatch") })
                assertTrue(broker.active(next))
                assertFalse(broker.drained())
            } finally { broker.clear() }
            withTimeout(2000) { while (!broker.drained()) yield() }
        }
    }

    @Test fun oldSameKeyRetirementCannotRemoveReplacementOrItsOtherSubscribers() = runBlocking<Unit> {
        val broker=CameraInputBroker()
        val draft=CameraRequest(1,Channel("Driver",1,racingNumber=77),false,1,2,3,4,
            "net","scope","private",540,55,22,draft=true)
        val entered=CompletableDeferred<Unit>()
        val finish=CompletableDeferred<Unit>()
        val replacement=CompletableDeferred<Unit>()
        val done=CompletableDeferred<Unit>()
        try {
            assertTrue(broker.submit(this,draft,1,1,{throw it}) {
                withContext(NonCancellable) { entered.complete(Unit); finish.await() }
            })
            withTimeout(2000) { entered.await() }
            broker.clear()
            assertFalse(broker.drained())
            assertTrue(broker.submit(this,draft,2,1,{throw it}) {
                try { replacement.complete(Unit); awaitCancellation() }
                finally { done.complete(Unit) }
            })
            yield()
            assertFalse("a draining IO call still owns the last slot",replacement.isCompleted)
            assertTrue(broker.active(draft.copy(draft=false)))
            assertTrue(broker.active(draft.copy(draft=false,director=true)))
            finish.complete(Unit)
            withTimeout(2000) { replacement.await() }
            broker.retain { !it.draft }
            broker.retain { it.director }
            assertFalse(done.isCompleted)
            assertTrue(broker.active(draft.copy(draft=false,director=true)))
            broker.retain { false }
            withTimeout(2000) { done.await() }
        } finally {
            finish.complete(Unit)
            broker.clear()
        }
    }

    @Test fun theSameDeadlineGuidesFetchAndStaging() {
        val a=PickerMediaWindow(0,0,1920000)
        val b=PickerMediaWindow(1920,1920000,1920000)
        assertSame(a,CameraDemand.deliveryParent(1100,a,b))
        assertSame(b,CameraDemand.deliveryParent(1100,a,b,950))
        assertSame(a,CameraDemand.deliveryParent(1300,a,b,150))
        assertSame(b,CameraDemand.deliveryParent(1300,a,b,150,9))
    }
    @Test fun lifecycleCompletionCannotMaskMissingRangeChecks() {
        for (route in CameraOutput.Route.entries) for (secure in listOf(false,true)) for(live in listOf(false,true)) {
            val suite=CameraSuite(CameraOutput(route,secure,live,route==CameraOutput.Route.GOOGLE || route==CameraOutput.Route.GRANDVISOR),1)
            CameraSuite.Phase.entries.forEach { suite.record(it,if (it==CameraSuite.Phase.RANGE) "NO_SAMPLE" else "OBSERVED","") }
            assertEquals("INCOMPLETE",suite.coverage)
            assertTrue(suite.checkpoint("FINISHED").contains("NO_EVIDENCE"))
            suite.record(CameraSuite.Phase.RANGE,"OBSERVED","")
            assertEquals("COMPLETE",suite.coverage)
        }
    }
    @Test fun boundedRetryRequiresTransientReadAndKeepsOriginalWindow() = runBlocking<Unit> {
        val states = mutableListOf<String>()
        val workers = ParallelCameraPreparation<String>(foreground=true) { _,state,_ -> states += state }
        suspend fun awaitDrain() = withTimeout(2000) { while (!workers.drained()) yield() }
        fun failRead(at:Long, error:Exception) =
            workers.submit(this,"request",at,1,{}) { throw error }
        assertTrue(failRead(0,java.net.SocketTimeoutException()))
        awaitDrain()
        assertFalse(failRead(1,java.net.SocketTimeoutException()))
        assertTrue(failRead(500,java.net.SocketTimeoutException()))
        awaitDrain()
        assertFalse(failRead(1000,java.net.SocketTimeoutException()))
        assertTrue(failRead(3000,java.net.ProtocolException()))
        awaitDrain()
        assertFalse(failRead(3500,java.net.SocketTimeoutException()))
        assertEquals(3,states.count { it=="FAILED" })
    }

    @Test fun latePartnerAndCutoffKeepOriginalDetection() {
        val coverage = DirectorEventCoverage()
        val output = CameraOutput(CameraOutput.Route.TV,false,true,false)
        val key = DirectorEventCoverage.Key(DirectorView.PREDICTOR,100,listOf("44","87"))
        val results = mutableListOf<DirectorEventCoverage.Result>()
        for (time in listOf(100L,400L,900L)) {
            coverage.sample(1,output,time,setOf(key),if(time==100L) setOf("44") else key.drivers.toSet(),results::add)
        }
        coverage.cutoff(results::add)
        assertEquals("TRUNCATED",results.single().reason)
        assertEquals(500L,results.single().togetherMs)
        coverage.sample(1,output,1200,setOf(key),key.drivers.toSet(),results::add)
        coverage.sample(1,output,1400,emptySet(),emptySet(),results::add)
        assertEquals(800L,results.last().togetherMs)
        assertEquals(100L,results.last().detected)
    }

    @Test fun staleSinkAndMissingVideoClockCannotQualify() {
        val evidence = A7SessionEvidence()
        val route = CameraOutput(CameraOutput.Route.PHONE,false,false,false)
        val seed = A7SessionEvidence.Sample(100,1,Any(),Any(),Any(),0,0,0,0,0,0,1,false,true,true,false,
            1000, ProgrammeSinkTrace.Clock(4,1000,50,0),route)
        val lines = mutableListOf<String>()
        evidence.observe(seed,lines::add)
        evidence.observe(seed.copy(now=600,videoPtsUs=1500),lines::add)
        evidence.observe(seed.copy(now=1100,videoPtsUs=null),lines::add)
        assertEquals(2L,evidence.faults)
        evidence.finish("STOP",lines::add)
        assertTrue(lines.last().contains("clockMissing=1 clockFaults=1"))
    }

    @Test fun sweepEveryFrameAcrossParentForOneThroughNineIncumbents() {
        val current = PickerMediaWindow(0,0,1_920_000)
        val next = PickerMediaWindow(1920,1_920_000,1_920_000)
        for (n in 1..9) for (read in listOf(0L,54L,181L,751L,2697L)) {
            var switched = false
            for (at in 0L until 1920L step 20) {
                val parent = CameraDemand.deliveryParent(at,current,next,read,n)
                assertTrue(parent===current || parent===next)
                if (switched) assertSame(next,parent)
                if (parent===next) switched = true
                if (read==0L) assertEquals(1920-at>=700,parent===current)
                if (read>=1920L) assertSame(next,parent)
            }
        }
    }

    @Test fun membershipChangeAndReorderCannotBorrowASiblingsPictures() {
        val store=PrebuiltCameraCut({ 0L }) { true }
        val group=PrebuiltCameraCut.Window(1,"authorized",331L*1920000L,1920000L,1)
        val owners=List(9) { Any() }
        for (n in 1..9) {
            val key=group.copy(incumbents=n)
            val inputs=owners.take(n)
            assertTrue(store.prepare(key) {
                Triple(n.toLong(),inputs.map { PrebuiltCameraCut.Input(byteArrayOf(1),it,5000L) },AutoCloseable {})
            })
            assertEquals(0L,store.adopt(key.copy(scope=2),inputs){error("stale grant")})
            assertEquals(0L,store.adopt(key.copy(network="changed"),inputs){error("stale network")})
            assertEquals(0L,store.adopt(key,inputs.dropLast(1)+Any()){error("wrong incumbent")})
            if (n>1) assertEquals(0L,store.adopt(key,inputs.reversed()){error("wrong order")})
            assertEquals(n.toLong(),store.adopt(key,inputs){true})
            assertEquals(0L,store.adopt(key,inputs){error("duplicate consumption")})
        }
    }

    @Test fun independentWorkersCanFinishBeforeASlowLeader() = runBlocking<Unit> {
        for (width in 1..3) {
            val pool=ParallelCameraPreparation<Int>(width,foreground=true)
            val finish=CompletableDeferred<Unit>()
            val seen=mutableListOf<Int>()
            try {
                repeat(width) { id ->
                    assertTrue(pool.submit(this,id,0L,width,{throw it}) {
                        if (id==0) finish.await()
                        seen.add(id)
                    })
                }
                yield()
                assertEquals((1 until width).toList(),seen)
                assertFalse(pool.submit(this,0,0L,width,{throw it}) { fail() })
            } finally { finish.complete(Unit) }
            withTimeout(2000) { while (!pool.drained()) yield() }
            assertEquals(0,seen.last())
        }
    }
}
