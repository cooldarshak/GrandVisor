package app.grandvisor

import app.grandvisor.tiled.ArchiveLaneCandidate
import app.grandvisor.tiled.ArchiveVodMediaException
import app.grandvisor.tiled.ArchiveWorkAdmission
import app.grandvisor.tiled.MetadataIndexShadow
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The actual JNI ABI, not a Kotlin simulation. No real playback effects. */
@RunWith(AndroidJUnit4::class)
class PlanA2NativeSessionShadowAndroidTest {
    @Test fun metadataIndexAcceptsFullMembershipAndReturnsEveryRetirementAcrossJni() {
        MetadataIndexShadow().use { index ->
            val lists = linkedSetOf<String>()
            val inits = linkedSetOf<String>()
            repeat(24) {
                val key = "manifest-$it"
                lists.add(key)
                index.put(1, key, "scope", 100, 1, true, lists, inits)
            }
            repeat(11) {
                val key = "init-$it"
                inits.add(key)
                index.put(2, key, "scope", 100, if (it < 7) 65536 else 16384, true, lists, inits)
            }
            assertTrue(index.ownedMutations)
            val receipt = checkNotNull(index.pruneOwned(100))
            assertEquals(35, receipt.retired.size)
            assertEquals(lists + inits, receipt.retired.toSet())
            assertEquals(0, receipt.survivors)
            assertEquals(Long.MAX_VALUE, receipt.nextExpiry)
        }
    }

    @Test fun metadataLookupCandidateUsesFreshExactMembershipAndRetiresOnMismatch() {
        val none=emptySet<String>()
        val retained=setOf("manifest")
        MetadataIndexShadow().use { index->
            index.prune(1,none,none)
            index.put(1,"manifest","wifi",100,10,true,retained,none)
            index.prune(50,retained,none)
            assertEquals(true,index.lookup(1,"manifest","wifi",true,true,true,retained,none,candidate=true,prunedAt=50))
            assertEquals(false,index.lookup(1,"manifest","mobile",true,false,false,retained,none,candidate=true,prunedAt=50))
            assertEquals(false,index.lookup(1,"missing","wifi",true,false,false,retained,none,candidate=true,prunedAt=50))
            assertEquals(true,index.lookup(1,"manifest","wifi",true,false,true,retained,none,candidate=true,prunedAt=50))
            index.prune(100,none,none)
            assertEquals(false,index.lookup(1,"manifest","wifi",true,false,false,none,none,candidate=true,prunedAt=100))
        }
        MetadataIndexShadow().use { index->
            index.prune(1,none,none)
            index.put(1,"manifest","wifi",100,10,false,retained,none)
            index.prune(50,retained,none)
            // The accepted native candidate owns membership; the historical
            // Kotlin hit hint must not override an exact native hit or miss.
            assertEquals(true,index.lookup(1,"manifest","wifi",true,false,false,retained,none,candidate=true,prunedAt=50))
            assertEquals(false,index.lookup(1,"missing","wifi",true,false,true,retained,none,candidate=true,prunedAt=50))
            // Explicit shadow diagnostics still qualify against the reference.
            // A genuine shadow disagreement retires the exact native model.
            index.lookup(1,"manifest","wifi",true,false,false,retained,none,candidate=false,prunedAt=50)
            assertNull(index.lookup(1,"manifest","wifi",true,false,true,retained,none,candidate=true,prunedAt=50))
        }
    }

    @Test fun nativeArchiveLaneCandidateRunsActualFifoOwnerAndRetiresOnClose() {
        val lines=java.util.Collections.synchronizedList(mutableListOf<String>())
        val seconds=java.util.concurrent.TimeUnit.SECONDS
        val budget=seconds.toNanos(10)
        val pool=java.util.concurrent.Executors.newFixedThreadPool(3)
        fun owner(max:Int)=ArchiveWorkAdmission(max,ArchiveLaneCandidate(max,isEnabled={true},report={lines.add(it)}))
        fun waitQueued(lane:ArchiveWorkAdmission,expected:Int) {
            val start=System.nanoTime()
            while(lane.queued()!=expected){
                assertTrue("Expected $expected queued work groups",System.nanoTime()-start<budget)
                Thread.yield()
            }
        }
        try {
            owner(2).use { lane->
                val entered=java.util.concurrent.CountDownLatch(1)
                val release=java.util.concurrent.CountDownLatch(1)
                val order=java.util.Collections.synchronizedList(mutableListOf<Int>())
                try {
                    val first=pool.submit<Int>{lane.run(budget){entered.countDown();assertTrue(release.await(10,seconds));order.add(0);0}}
                    assertTrue(entered.await(10,seconds))
                    val second=pool.submit<Int>{lane.run(budget){order.add(1);1}}
                    waitQueued(lane,1)
                    val third=pool.submit<Int>{lane.run(budget){order.add(2);2}}
                    waitQueued(lane,2)
                    val full=runCatching{lane.run(budget){error("Full queue ran work")}}.exceptionOrNull()
                    assertTrue(full is ArchiveVodMediaException && full.retryable)
                    release.countDown()
                    assertEquals(0,first.get(10,seconds).toInt())
                    assertEquals(1,second.get(10,seconds).toInt())
                    assertEquals(2,third.get(10,seconds).toInt())
                    assertEquals(listOf(0,1,2),order)
                } finally { release.countDown() }
            }
            owner(1).use { lane->
                val entered=java.util.concurrent.CountDownLatch(1)
                val release=java.util.concurrent.CountDownLatch(1)
                try {
                    val active=pool.submit<Int>{lane.run(budget){entered.countDown();assertTrue(release.await(10,seconds));7}}
                    assertTrue(entered.await(10,seconds))
                    val waiter=pool.submit<Int>{lane.run(budget){error("Closed waiter ran work")}}
                    waitQueued(lane,1)
                    lane.close()
                    val closed=runCatching{waiter.get(10,seconds)}.exceptionOrNull()
                    assertTrue(closed is java.util.concurrent.ExecutionException && closed.cause is java.io.IOException)
                    assertFalse(active.isDone)
                    release.countDown()
                    assertEquals(7,active.get(10,seconds).toInt())
                } finally { release.countDown() }
            }
            val claim="op=${ArchiveLaneCandidate.TRY_CLAIM} "
            assertEquals("Each admitted waiter uses one atomic claim",2,lines.count{
                claim in it && "actual=${ArchiveLaneCandidate.ACTIVE} " in it && "verdict=APPLIED" in it
            })
            assertFalse("The adapter must not poll and then issue a second claim",lines.any{
                "op=${ArchiveLaneCandidate.POLL} " in it || "op=${ArchiveLaneCandidate.CLAIM} " in it
            })
            assertTrue(lines.any{"op=${ArchiveLaneCandidate.CANCEL} " in it&&"verdict=APPLIED" in it})
            assertEquals(2,lines.count{"close=CONFIRMED" in it})
            assertFalse(lines.any{"FALLBACK" in it||"UNAVAILABLE" in it||"UNCONFIRMED" in it})

            val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
            val receipt = try {
                for (prefetch in listOf(false, true)) {
                    ArchiveWorkAdmission(1, ArchiveLaneCandidate(1, isEnabled = { true }),
                        prefetch = prefetch, enabled = { true }).use { lane ->
                        val entered = java.util.concurrent.CountDownLatch(1)
                        val release = java.util.concurrent.CountDownLatch(1)
                        try {
                            val active = pool.submit<Int> { lane.run(budget, 1) {
                                entered.countDown()
                                assertTrue(release.await(10, seconds))
                                7
                            } }
                            assertTrue(entered.await(10, seconds))
                            val queued = pool.submit<Int> { lane.run(budget, 1) { 9 } }
                            waitQueued(lane, 1)
                            release.countDown()
                            assertEquals(7, active.get(10, seconds).toInt())
                            assertEquals(9, queued.get(10, seconds).toInt())
                        } finally { release.countDown() }
                    }
                }
                capture.finish()
            } finally { capture.finish() }
            assertEquals(0, receipt.getInt("findings"))
            assertEquals(0, receipt.getInt("unmatchedArchiveClaims"))
            val claims = receipt.getJSONObject("nativeArchiveGrantsByRoute")
            assertEquals(1, claims.getInt("FOREGROUND_TRY_CLAIM"))
            assertEquals(1, claims.getInt("PREFETCH_TRY_CLAIM"))
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10,seconds))
        }
    }

    @Test fun schedulerShadowRetiresExactGroupAcrossSeekGeneration() {
        val v=NativeSessionShadow.VERSION
        fun limit(op:Int,now:Long,buffered:Long,speed:Float,cache:Long,forecast:Long)=
            NativeSessionShadow.nativeArchiveWarmLimit(v,op,2,true,true,now,1000,buffered,speed,25000,45,60,cache,forecast)
        assertEquals(1,limit(1,3000,28000,1.5f,0,0))
        assertEquals(2,limit(1,3000,27999,1.5f,0,0))
        assertEquals(0,limit(2,2000,30000,1f,6,10))
        assertEquals(2,limit(2,2000,30000,1f,5,10))
        assertEquals(2,limit(2,3001,60000,1f,15,10))
        assertEquals(-1,limit(3,2000,30000,1f,6,10))
        assertEquals(0L,NativeSessionShadow.nativeSchedulerOpen(v+1,1))
        val owner=NativeSessionShadow.nativeSchedulerOpen(v,1)
        assertTrue(owner>0)
        fun admit(epoch:Long,number:Int,optional:Boolean)=NativeSessionShadow.nativeSchedulerAdmit(v,owner,epoch,number,optional,1,100,8)
        fun event(op:Int,ticket:Long,arg:Long)=NativeSessionShadow.nativeSchedulerEvent(v,owner,op,ticket,arg)
        try {
            val warm=admit(1,1,true);assertTrue(warm>0);assertEquals(1,event(1,warm,2))
            val mandatory=admit(1,2,false);assertTrue(mandatory>0);assertEquals(1,event(1,mandatory,3))
            val queued=admit(1,3,false);assertTrue(queued>0)
            val seek=admit(2,2,false);assertTrue(seek>0)
            assertEquals(1,event(2,queued,0))
            assertEquals(1,event(2,warm,1));assertEquals(1,event(1,seek,4))
            assertEquals(1,event(2,mandatory,1));assertEquals(1,event(2,seek,1))
        }finally{assertEquals(1,event(3,0,0))}
        assertEquals(0,event(1,1,5))
    }
    @Test fun nativeControlPreEffectsMatchKotlinAndRejectUnknownWire() {
        val version=NativeSessionShadow.VERSION
        val input = longArrayOf(1,12,2,3,12,2,3,1_000_000,701_000_000,1_000_000,3,2,
            1,1,10_000,2_000,0,1,2,4,1_000_000,1_100_000,150,1_000,1_300_000)
        val output = LongArray(8)
        val expected = longArrayOf(12,2,3,701_000_000,3,4,1_300_000,0)
        assertEquals(0,NativeSessionShadow.nativeCameraDecision(version,input,output))
        assertArrayEquals(expected,output)
        input[5]++
        assertEquals(2,NativeSessionShadow.nativeCameraDecision(version,input,output))
        assertEquals(-1,NativeSessionShadow.nativeCameraDecision(version,input.copyOf(53),output))
        assertArrayEquals(expected,output)
        fun check(op:Int,a:Int,b:Int,flags:Int,d:PlaybackControlEffectPolicy.Decision){
            assertEquals(d.ordinal+1,NativeSessionShadow.nativeControlDecision(version,op,a,b,flags))
        }
        for(a in 0..3)for(b in 0..3)for(failed in listOf(false,true))
            check(1,a,b,if(failed)1 else 0,PlaybackControlEffectPolicy.quality(a,b,failed))
        for(flags in 0..3)check(2,0,0,flags,PlaybackControlEffectPolicy.audio(flags and 1!=0,flags and 2!=0))
        for(flags in 0..7)check(5,0,0,flags,PlaybackControlEffectPolicy.castPrepare(flags and 1!=0,flags and 2!=0,flags and 4!=0))
        for(a in listOf(1f,1.5f))for(b in listOf(1f,1.5f,0f,Float.NaN))
            for(flags in 0..3)check(3,a.toRawBits(),b.toRawBits(),flags,
                PlaybackControlEffectPolicy.speed(a,b,flags and 1!=0,flags and 2!=0))
        for(flags in 0..15)check(4,0,0,flags,PlaybackControlEffectPolicy.decoder(
            flags and 1!=0,flags and 2!=0,flags and 4!=0,flags and 8!=0))
        assertEquals(0,NativeSessionShadow.nativeControlDecision(version+1,1,0,0,0))
        assertEquals(0,NativeSessionShadow.nativeControlDecision(version,4,0,0,16))
    }

    @Test fun controlReceiptsProveCallbackOutcomeOnTheActualBoundReducer() {
        val coordinator = SelectionTransitionCoordinator<Unit,Unit>()
        val router = PlaybackControlRouter(coordinator,
            { coordinator.authority().mode == "RUST_CANDIDATE" }, { false }, { true },
            coordinator::disableNativeShadow)
        val capture = checkNotNull(PlanA31OwnerTrace.beginControls())
        var effects = 0
        val failure = IllegalStateException("platform test callback")
        val report = try {
            assertTrue(coordinator.enableOrdinaryCandidate {})
            fun quality(apply: () -> Unit) = router.dispatch(1,0,1,0,{ error("Unexpected reference decision") },apply)
            assertEquals(PlaybackControlEffectPolicy.Decision.APPLY,quality { effects++ })
            assertSame(failure,runCatching { quality { throw failure } }.exceptionOrNull())
            assertEquals(PlaybackControlEffectPolicy.Decision.NO_CHANGE,
                router.dispatch(1,1,1,0,{ error("Unexpected reference decision") }) { fail("No-change ran an effect") })
            assertEquals(PlaybackControlEffectPolicy.Decision.STALE,
                router.dispatch(2,0,0,0,{ error("Unexpected reference decision") }) { fail("Stale control ran an effect") })
            val retired = checkNotNull(coordinator.reduceControl(0,0,0,0))
            assertEquals("ORDINARY",retired.route)
            assertEquals(0,retired.wire)
            assertTrue(coordinator.enableNativeCandidate {})
            assertFalse(coordinator.enableOrdinaryCandidate {})
            assertEquals(PlaybackControlEffectPolicy.Decision.APPLY,quality { effects++ })
            assertEquals(PlaybackControlEffectPolicy.Decision.APPLY,
                router.dispatch(5,flags=0,fallback={PlaybackControlEffectPolicy.castPrepare(false,false,false)}) { effects++ })
            assertEquals(3,effects)
            capture.finish()
        } finally {
            coordinator.disableNativeShadow()
            capture.finish()
        }
        val routes = report.getJSONObject("routes")
        val ordinary = routes.getJSONObject("ORDINARY")
        assertEquals(1,ordinary.getInt("nativeCompleted"))
        assertEquals(1,ordinary.getInt("failed"))
        assertEquals(2,ordinary.getInt("skipped"))
        assertEquals(1,routes.getJSONObject("CANDIDATE").getInt("nativeCompleted"))
        val platform = routes.getJSONObject("PLATFORM")
        assertEquals(1,platform.getInt("completed"))
        assertEquals(0,platform.getInt("nativeCompleted"))
    }

    @Test fun batchedNativeMapPoseMatchesActualKotlinDrawOwner() {
        val native=NativeMapPoseCandidate(floatArrayOf(0f,1f,2f,10f,20f,-5f,30f),listOf("1","2"))
        val reference=MapDotMotion()
        val a=OverlayDrawCar("1");val b=OverlayDrawCar("2")
        fun frame(at:Long,epoch:Long,vararg cars:OverlayDrawCar){
            reference.beginFrame(at,epoch)
            var count=0
            assertTrue(native.draw(cars.toList(),at,epoch,1.5f){car,x,y->
                val expected=reference.sample(car.number,10f+(-car.y+5f)*2f,20f+(30f-car.x)*2f,1.5f)
                assertEquals(expected.x,x,0.0001f)
                assertEquals(expected.y,y,0.0001f)
                assertEquals(cars[count].number,car.number)
                count++
            })
            assertEquals(cars.size,count)
        }
        a.x=10f;a.y=4f;b.x=11f;b.y=5f
        frame(100,1,a,b)
        a.x=20f;b.y=7f
        frame(116,1,b,a)
        frame(116,1,a,b)
        a.x=21f
        frame(116,1,a)
        frame(132,1)
        frame(148,1,a,b)
        a.x=25f
        frame(100,2,a,b)
        frame(451,2,a,b)
        assertFalse(native.draw(listOf(a,a),460,2,1.5f){_,_,_->fail("Rejected duplicate drew a command")})
    }

    @Test fun shadowChannelChecksVersionAndOwnerGeneration() {
        val version=NativeSessionShadow.VERSION
        assertEquals(0L,NativeSessionShadow.nativeOpen(version+1))
        assertTrue(app.grandvisor.tiled.NativeHotPath.available())
        fun registrations()=checkNotNull(app.grandvisor.tiled.NativeStitchingEngine.playbackRegistrySnapshot())
        val original=registrations()
        assertEquals(9,original.size)
        assertEquals(1L,original[0])
        val owner=NativeSessionShadow.nativeOpen(version)
        assertTrue(owner>0L)
        val out=LongArray(NativeSessionShadow.SNAPSHOT_WORDS)
        try {
            assertArrayEquals(original.clone().also{it[1]++},registrations())
            fun command(op:Int,arg:Long,request:Long,expected:LongArray) {
                assertEquals(1,NativeSessionShadow.nativeCommand(version,owner,op,arg,request,out))
                assertArrayEquals(expected,out)
            }
            command(1,100,501,longArrayOf(1,1,100,1,501))
            command(1,100,502,longArrayOf(1,2,100,2,502))
            command(2,1,0,longArrayOf(5,2,100,2,502))
            command(2,2,0,longArrayOf(2,2,100,0,0))
            assertEquals(0,NativeSessionShadow.nativeCommand(version,owner,4,200,0,LongArray(4)))
            command(4,200,0,longArrayOf(4,2,200,0,0))
            val seek=ControlSeekBatch()
            val seekOut=LongArray(3)
            var compared=0
            seek.setObserver{op,arg,returned,pending,effect->
                assertEquals(1,NativeSessionShadow.nativeSeekCommand(version,owner,op,arg,seekOut))
                assertArrayEquals(longArrayOf(effect.toLong(),returned,pending),seekOut)
                compared++
            }
            assertTrue(seek.offer(-50))
            assertFalse(seek.offer(3_000))
            assertEquals(3_000L,seek.take())
            seek.offer(10_000)
            seek.clear()
            assertNull(seek.take())
            assertEquals(6,compared)
            assertEquals(0,NativeSessionShadow.nativeSeekCommand(version,owner,1,123,LongArray(2)))

        } finally {
            assertEquals(1,NativeSessionShadow.nativeClose(version,owner))
        }
        assertEquals(0,NativeSessionShadow.nativeCommand(version,owner,4,100,0,out))
        assertEquals(0,NativeSessionShadow.nativeClose(version,owner))
        assertEquals(1,NativeSessionShadow.nativeRetireAfterDrain(version,owner))
        assertEquals(0,NativeSessionShadow.nativeRetireAfterDrain(version,Long.MAX_VALUE))
        assertArrayEquals(original,registrations())
    }
}
