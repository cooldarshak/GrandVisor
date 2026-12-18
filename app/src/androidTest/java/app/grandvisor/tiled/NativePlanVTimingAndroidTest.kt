package app.grandvisor.tiled

import app.grandvisor.*
import org.junit.Assert.*
import org.junit.Test

/** Exact packed-history ownership and boundary tests, not a CPU benchmark. */
class NativePlanVTimingAndroidTest {
    @Test fun retainedLiveTimingUsesActualNativeRecordsAndSharesSealedHistory() {
        val start = 1_800_000_000_000L
        fun row(i: Int) = streamLine(i * 100L, """{"Lines":{"16":{"Position":${i % 20 + 1}}}}""")
        val owner = DriverTimingParser.RetainedLiveHistory(start, true)
        val firstText = (0 until 2048).joinToString("") { row(it) }
        val first = checkNotNull(owner.append(firstText, "")).getValue("16")
        assertTrue(first.snapshotTimeline.handle > 0L)
        val tail = (2048 until 2080).joinToString("") { row(it) }
        val second = checkNotNull(owner.append(tail, "")).getValue("16")
        val expected = DriverTimingParser.parse(firstText + tail, start).getValue("16")
        assertEquals(2080L, owner.consumedRecords)
        assertEquals(2080, owner.nativeRecords)
        assertEquals(2048, first.snapshotTimeline.size)
        assertTrue(second.snapshotTimeline.handle > 0L)
        assertArrayEquals(expected.times, second.times)
        assertEquals(expected.states.size, second.states.size)
        for (i in expected.states.indices) assertEquals(expected.atSnapshot(i, expected.snapshotTimeline[i]), second.atSnapshot(i, second.snapshotTimeline[i]))
        assertSame(second, checkNotNull(owner.append("", "")).getValue("16"))
        assertNull(owner.append(row(0), ""))
        assertEquals(2080L, owner.consumedRecords)
    }

    @Test fun retainedLiveCoordinateWindowsUseActualPackedBlocksAndFallbackExactly() {
        val earlier=TrackBuilder(true)
        val live=TrackBuilder(true)
        for(i in 0 until 2070)earlier.add(i*100L,i.toFloat(),-i.toFloat()-1f)
        for(i in 2068 until 2080)live.add(i*100L,i.toFloat(),-i.toFloat()-1f)
        val first=live.build(earlier)
        assertEquals(2080,first.n)
        assertTrue(first.timeline.handle>0&&first.coordinates.handle>0)
        val binding=checkNotNull(NativeHotPath.bindPositionSampler(
            longArrayOf(first.timeline.handle),longArrayOf(first.coordinates.handle),intArrayOf(first.n),arrayOf(first)))
        val state=longArrayOf(-1,Long.MIN_VALUE,0);val xy=FloatArray(2);val active=IntArray(1)
        try {
            for(time in listOf(0L,204_750L,206_850L,207_900L,0L)){
                assertTrue(binding.sample(time,state,xy,active))
                assertEquals(1,active[0])
                val expected=checkNotNull(first.at(time))
                assertArrayEquals(floatArrayOf(expected.first,expected.second),xy,0f)
            }
        } finally { binding.close() }
        live.add(208_000L,2080f,-2080f)
        val next=live.build(earlier)
        assertTrue(next.coordinates.handle>0)
        assertSame(next,live.build(earlier))
        assertNull(first.at(208_000L))
        live.add(208_100L,2080.25f,-2081f)
        val fallback=live.build(earlier)
        assertEquals(0L,fallback.coordinates.handle)
        assertEquals(2080.25f to -2081f,fallback.at(208_100L))
        assertNull(next.at(208_100L))
    }

    @Test fun floorWindowRetainsDuplicateAndMaxTimestampBoundaries() {
        val base=1_800_000_000_000L
        val raw=longArrayOf(base,base+1,base+1,base+4)
        val compact=checkNotNull(NativeHotPath.compactTimesBlock(raw,raw.size))
        val times=arrayOf(null,longArrayOf(base-10,Long.MAX_VALUE))
        val counts=intArrayOf(raw.size,2)
        val handles=longArrayOf(compact.handle(),0)
        val indices=intArrayOf(-1,-1)
        val validity=LongArray(3)
        fun check(now:Long, expect:IntArray, lower:Long, upper:Long, unbounded:Long) {
            assertTrue(NativeHotPath.floorIndicesWithCompactWindow(times,counts,handles,now,indices,validity))
            assertArrayEquals(expect,indices)
            assertArrayEquals(longArrayOf(lower,upper,unbounded),validity)
        }
        check(base-20,intArrayOf(-1,-1),Long.MIN_VALUE,base-10,0)
        check(base+1,intArrayOf(2,0),base+1,base+4,0)
        check(base+5,intArrayOf(3,0),base+4,Long.MAX_VALUE,0)
        check(Long.MAX_VALUE,intArrayOf(3,1),Long.MAX_VALUE,Long.MAX_VALUE,1)
        check(base,intArrayOf(0,0),base,base+1,0)
        val max=checkNotNull(NativeHotPath.compactTimesBlock(longArrayOf(Long.MAX_VALUE-4,Long.MAX_VALUE),2))
        val bound=checkNotNull(NativeHotPath.bindFloorSampler(longArrayOf(compact.handle(),0,max.handle()),
            intArrayOf(raw.size,0,2),arrayOf(compact,max)))
        val result=IntArray(3)
        try {
            for(now in listOf(base-1,base+1,base+4,Long.MAX_VALUE-4,Long.MAX_VALUE,base)){
                result.fill(Int.MAX_VALUE)
                assertTrue(bound.sample(now,result,validity))
                assertEquals(raw.indexOfLast{it<=now},result[0]);assertEquals(-1,result[1])
                assertEquals(if(now==Long.MAX_VALUE)1 else if(now>=Long.MAX_VALUE-4)0 else -1,result[2])
                if(now==Long.MAX_VALUE)assertArrayEquals(longArrayOf(Long.MAX_VALUE,Long.MAX_VALUE,1),validity)
            }
        }finally{bound.close()}
        assertFalse(bound.sample(base,result,validity))
        java.lang.ref.Reference.reachabilityFence(compact)
    }

    @Test fun scopedPositionBindingMatchesMixedPathAcrossGapsAndSeeks() {
        val count=128
        val times=LongArray(count){ i->i*100L+if(i>=64)8000L else 0L }
        val xs=FloatArray(count){it*2f}
        val ys=FloatArray(count){-it*3f}
        val t=checkNotNull(NativeHotPath.compactTimes(times,count))
        val p=checkNotNull(NativeHotPath.compactCoordinates(xs,ys,count))
        val timeHandles=longArrayOf(t.handle())
        val pointHandles=longArrayOf(p.handle())
        val counts=intArrayOf(count)
        val sampler=checkNotNull(NativeHotPath.bindPositionSampler(timeHandles,pointHandles,counts,arrayOf(t,p)))
        val referenceState=longArrayOf(-1,Long.MIN_VALUE,0)
        val boundState=referenceState.copyOf()
        val reference=FloatArray(2); val actual=FloatArray(2)
        val referenceActive=IntArray(1);val actualActive=IntArray(1)
        try {
            for(now in listOf(-100L,0L,17L,40L,120L,6320L,6400L,14400L,times.last(),times.last()+1,400L,401L)){
                assertTrue(NativeHotPath.samplePositionsPacked(arrayOfNulls<LongArray>(1),arrayOfNulls<FloatArray>(1),arrayOfNulls<FloatArray>(1),
                    counts,timeHandles,pointHandles,now,referenceState,reference,referenceActive))
                assertTrue(sampler.sample(now,boundState,actual,actualActive))
                assertArrayEquals(referenceState,boundState)
                assertArrayEquals(referenceActive,actualActive)
                assertArrayEquals(reference,actual,0f)
            }
        } finally { sampler.close() }
        assertFalse(sampler.sample(0,boundState,actual,actualActive))
        sampler.close()
        verifyFusedMapPose()
        verifyRetainedTowerOwner()
        verifyTowerIntervalRetention()
        verifyCastPrediction()
        verifyNativeMetadataPayload()
        val fixture = app.grandvisor.PlanA31Qualification.metadataFixture(
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext)
        assertEquals("NATIVE_STORE_AND_READ_VERIFIED", fixture.getString("status"))
        assertEquals(0L, fixture.getLong("retiredPayloadBytes"))
        verifyLateNativeMetadataOwner()
        val outline=floatArrayOf(0f,0f,10f,0f,10f,20f,-5f,15f)
        val packet=java.nio.ByteBuffer.allocateDirect(8+8*outline.size)
        assertTrue(NativeHotPath.prepareGeometry(outline,packet))
        val projected=FloatArray(outline.size)
        assertTrue(NativeHotPath.projectCircuitOutline(packet.asReadOnlyBuffer(),floatArrayOf(0f,1f,2f,10f,20f,-5f,30f),projected))
        assertArrayEquals(floatArrayOf(20f,80f,20f,60f,-20f,60f,-10f,90f),projected,0f)
        val geometry=TrackGeometry(outline)
        val sharedA=checkNotNull(NativeCircuitOwners.acquire(geometry))
        assertSame(sharedA,NativeCircuitOwners.acquire(geometry))
        val owner=NativeCircuitProjection(geometry)
        assertArrayEquals(projected,owner.projectOutline(floatArrayOf(0f,1f,2f,10f,20f,-5f,30f)),0f)
        assertEquals(geometry.progress(5f,0f),owner.progress(5f,0f)!!,0.000001f)
        assertArrayEquals(geometry.pointAt(0.15f),owner.pointAt(0.15f),0.000001f)
        val bytes=checkNotNull(NativeHotPath.circuitOwnerSnapshot())
        assertTrue(bytes[0]>=1L&&bytes[1]>=8+outline.size*8L)
        java.lang.ref.Reference.reachabilityFence(sharedA)
    }

    /** Actual Rust-backed cache admission, read and retirement. */
    private fun verifyNativeMetadataPayload(){
        val cache=FiniteArchiveMetadataReuse(indexMode={FiniteArchiveMetadataReuse.IndexMode.CANDIDATE},
            nativeContext=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext,nowMs={100L})
        val scope=cache.scope("fixture","account","entitlement")
        val key=FiniteArchiveMetadataReuse.InitKey("fixture",0,4)
        val bytes=byteArrayOf(1,2,3,4)
        val evidence=PlanA2ActivationEvidence.begin()
        try{
            assertTrue(scope.rememberInit(key,bytes,1000))
            assertEquals(4L,cache.payloadOwnership()["nativeLeaseBytes"])
            assertEquals(0L,cache.payloadOwnership()["heapBytes"])
            val hit=checkNotNull(scope.initialization(key));assertArrayEquals(bytes,hit)
            hit.fill(0)
            assertArrayEquals(bytes,scope.initialization(key))
            assertEquals(2L,cache.lookupTotals()["NATIVE_METADATA_PAYLOAD_READ"])
            for(i in 1..8)assertTrue(scope.rememberInit(key.copy(offset=i*4L),bytes,1000))
            assertNull(scope.initialization(key))
            assertEquals(32L,cache.payloadOwnership()["nativeLeaseBytes"])
            assertEquals(9L,evidence.counts.get(PlanA2ActivationEvidence.Event.METADATA_NATIVE_MUTATION_APPLIED.ordinal))
            cache.constrainMedia(true)
            assertEquals(0L,cache.payloadOwnership()["logicalBytes"])
            assertNull(scope.initialization(key))
            assertEquals(0L,cache.lookupTotals()["NATIVE_METADATA_PAYLOAD_RETIRE_FAILED"])
        }finally{try{cache.clear()}finally{PlanA2ActivationEvidence.end(evidence)}}
    }

    private fun verifyLateNativeMetadataOwner() {
        var epoch: Any? = null
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(
            indexMode = { if (epoch == null) FiniteArchiveMetadataReuse.IndexMode.OFF
                          else FiniteArchiveMetadataReuse.IndexMode.CANDIDATE },
            ordinaryIndexOwner = { epoch }, nowMs = { now })
        val scope = cache.scope("fixture","account","entitlement")
        val keys = (0L..8L).map { FiniteArchiveMetadataReuse.InitKey("late",it,1L) }
        try {
            for (i in 0..7) assertTrue(scope.rememberInit(keys[i],byteArrayOf(i.toByte()),100L+i))
            assertNotNull(scope.initialization(keys.first()))
            val before = cache.payloadOwnership()
            epoch = Any()
            assertArrayEquals(byteArrayOf(0),scope.initialization(keys.first()))
            assertEquals(before,cache.payloadOwnership())
            assertEquals(1L,cache.lookupTotals()["INDEX_CANDIDATE_HIT"])
            assertTrue(scope.rememberInit(keys.last(),byteArrayOf(8),200L))
            assertNull(scope.initialization(keys[1]))
            now = 200L
            assertNull(scope.initialization(keys.first()))
            assertEquals(2L,cache.lookupTotals()["INDEX_CANDIDATE_MISS"])
            assertEquals(0L,cache.lookupTotals()["INDEX_CANDIDATE_FALLBACK"])
        } finally { cache.clear() }
    }

    private fun verifyCastPrediction(){
        val n=128
        val times=LongArray(n){i->i*100L+if(i>=64)8000L else 0L}
        val t=checkNotNull(TimingTimestamps.packed(times,n))
        val coordinates=checkNotNull(TimingCoordinates.packed(FloatArray(n){it*2f},FloatArray(n){-it*3f},n))
        val track=DriverTrack(t,coordinates,n)
        val timing=SessionTiming(type="Race",drivers=emptyMap(),tracks=mapOf("1" to track),states=emptyMap(),
            outline=floatArrayOf(0f,0f,1f,0f,1f,1f),hasStartFinish=true,corners=emptyList(),startUtcMs=0L)
        val evidence=PlanA2ActivationEvidence.begin()
        try{
            val owner=app.grandvisor.cast.NativeCastPrediction(timing)
            try{
                for((i,now)in listOf(0L,1000L,6200L,6500L,14400L,20000L,1000L).withIndex()){
                    val steps=if(i%2==0)3 else 6
                    assertNotNull(owner.sample(now,steps))
                    for(step in 1..steps){
                        val ref=track.atOrFirst(now+step*200L)
                        assertEquals(ref?.first?:-99f,owner.x("1",step,-99f),0f)
                        assertEquals(ref?.second?:-99f,owner.y("1",step,-99f),0f)
                    }
                    assertEquals(-99f,owner.x("1",steps+1,-99f),0f)
                }
            }finally{owner.close()}
            assertNull(owner.sample(1000L,3))
            val rows=evidence.boundaryRows().filter{it.op==PlanA2ActivationEvidence.BoundaryOp.CAST_PREDICTION_JNI}
            assertEquals(7L,rows.sumOf{it.accepted})
        }finally{PlanA2ActivationEvidence.end(evidence)}
    }

    private fun verifyTowerIntervalRetention(){
        fun row(rank:Int)=DriverLaps.Snapshot(position=rank,sectors=emptyList(),lapSectors=emptyList(),
            lastLap=null,gap=null,inPit=false,toLeader=null,ahead=null)
        val timing=SessionTiming(type="Race",drivers=mapOf("44" to DriverInfo("44","HAM",0xFF22CCAA.toInt())),
            tracks=emptyMap(),states=emptyMap(),outline=floatArrayOf(0f,0f,1f,0f,1f,1f),hasStartFinish=true,
            corners=emptyList(),startUtcMs=1000L,
            laps=linkedMapOf("44" to DriverLaps(longArrayOf(1000,2000),listOf(row(2),row(1)),longArrayOf()),
                "1" to DriverLaps(longArrayOf(1000,2000),listOf(row(1),row(2)),longArrayOf())),
            tyres=mapOf("44" to TyreLog(longArrayOf(1000),listOf(Tyre("SOFT",5)))))
        timing.speeds=mapOf("44" to SpeedLog(longArrayOf(1000,1500),shortArrayOf(260,275),2,shortArrayOf(6,7)))
        OverlayTowerSampler(timing).use{reference->
            OverlayTowerSampler(timing,nativeRequested=true,nativeTowerOrderCandidate=true).use{candidate->
                val before = candidate.sample(1100L)
                assertEquals(reference.sample(1100L),before)
                val retained = candidate.retainedRowIntervalHits
                val after = candidate.sample(1500L)
                assertEquals(reference.sample(1500L),after)
                assertSame(before.rows,after.rows)
                assertNotEquals(before.speeds,after.speeds)
                assertEquals(retained+1,candidate.retainedRowIntervalHits)
                for(now in listOf(1100L,1200L,2100L,2200L,6000L,6001L,1000L,1100L))
                    assertEquals(reference.sample(now),candidate.sample(now))
                assertTrue(candidate.retainedRowIntervalHits>=3)
                assertTrue(candidate.retainedSpeedIntervalHits>=3)
                assertEquals(reference.sample(6100),candidate.sample(6100))
                val next=SessionTiming(timing.type,timing.drivers,timing.tracks,timing.states,timing.outline,
                    timing.hasStartFinish,timing.corners,timing.startUtcMs,laps=timing.laps,
                    tyres=timing.tyres,weather=timing.weather)
                assertTrue(reference.updateSource(next))
                assertTrue(candidate.updateSource(next))
                assertEquals(reference.sample(5900,timing.speeds),candidate.sample(5900,timing.speeds))
            }
        }
    }

    private fun verifyRetainedTowerOwner(){
        val owner=checkNotNull(NativeHotPath.openTowerOrderOwner())
        val second=checkNotNull(NativeHotPath.openTowerOrderOwner())
        val ids=intArrayOf(4,1,7,2);val ranks=intArrayOf(2,1,1,99);val out=IntArray(4)
        try{
            assertEquals(2,owner.order(ids,ranks,4,out));assertArrayEquals(intArrayOf(1,2,0,3),out)
            assertEquals(1,owner.order(ids,ranks,4,out));assertEquals(2,second.order(ids,ranks,4,out))
            assertEquals(0,owner.order(intArrayOf(4,4),intArrayOf(1,2),2,out))
            assertEquals(1,owner.order(ids,ranks,4,out))
        }finally{owner.close();second.close()}
        assertEquals(0,owner.order(ids,ranks,4,out))
    }

    /** Execute the packaged bound-map symbol, comparing one fused call to
     * the two existing production native calls over the same compact source. */
    private fun verifyFusedMapPose() {
        val count=128
        val times=LongArray(count){i->1000L+i*100L+if(i>=64)8000L else 0L}
        val xs=FloatArray(count){it*2f}; val ys=FloatArray(count){-it*3f}
        val t=checkNotNull(NativeHotPath.compactTimes(times,count))
        val p=checkNotNull(NativeHotPath.compactCoordinates(xs,ys,count))
        val binding=checkNotNull(NativeHotPath.bindPositionSampler(longArrayOf(t.handle()),longArrayOf(p.handle()),intArrayOf(count),arrayOf(t,p)))
        val projection=floatArrayOf(0f,1f,2f,10f,20f,-5f,30f)
        val fused=NativeHotPath.createRetainedMapPose(projection)
        val separate=NativeHotPath.createRetainedMapPose(projection)
        assertTrue(fused>0 && separate>0)
        val state=longArrayOf(-1,Long.MIN_VALUE,0); val referenceState=state.copyOf()
        val xy=FloatArray(2); val active=IntArray(1); val projected=FloatArray(2)
        val reference=FloatArray(2); val referenceActive=IntArray(1)
        val input=java.nio.ByteBuffer.allocateDirect(32*12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val output=java.nio.ByteBuffer.allocateDirect(32*8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        try {
            for((i,now) in listOf(900L,1000L,1017L,1040L,1200L,7320L,7400L,15400L,times.last(),times.last()+1,1400L,1401L).withIndex()) {
                val eligible=i%4!=1
                val epoch=1L+i/6
                assertTrue(binding.sampleMapPose(fused,now,epoch,1.5f,state,intArrayOf(0),intArrayOf(if(eligible)1 else 0),xy,active,projected))
                assertTrue(binding.sample(now,referenceState,reference,referenceActive))
                assertArrayEquals(referenceState,state); assertArrayEquals(referenceActive,active); assertArrayEquals(reference,xy,0f)
                val draw=eligible&&referenceActive[0]==1
                if(draw){input.putInt(0,0);input.putFloat(4,reference[0]);input.putFloat(8,reference[1])}
                assertTrue(NativeHotPath.retainedMapPoseFrame(separate,now,epoch,1.5f,if(draw)1 else 0,input,output))
                if(draw){assertEquals(output.getFloat(0),projected[0],0.001f);assertEquals(output.getFloat(4),projected[1],0.001f)}
            }
            assertFalse(binding.sampleMapPose(fused,1000,9,1.5f,state,intArrayOf(32),intArrayOf(1),xy,active,projected))
        } finally {
            assertTrue(NativeHotPath.destroyRetainedMapPose(fused))
            assertTrue(NativeHotPath.destroyRetainedMapPose(separate))
            binding.close()
        }
        assertFalse(binding.sampleMapPose(fused,1000,9,1.5f,state,intArrayOf(0),intArrayOf(1),xy,active,projected))
    }
}
