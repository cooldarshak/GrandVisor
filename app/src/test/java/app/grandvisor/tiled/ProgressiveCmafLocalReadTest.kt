package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.io.IOException

class ProgressiveCmafLocalReadTest {
    @Test fun retryNeverCarriesPreparedRecoveryIdentityEvenForTheSameNumberAndEpoch() {
        fun candidate() = ProgressiveCmafLocalRead(1, 1, 0, -1, { true }, { fail("Unexpected poison") })
        candidate().use { prepared ->
            candidate().use { retry -> assertNotSame(prepared.readIdentity, retry.readIdentity) }
        }
    }

    @Test fun progressiveFlagsKeepPictureCropAndLoopFilteringIndependent() {
        assertEquals(0.toShort(), progressivePictureFlags(false, false))
        assertEquals(1.toShort(), progressivePictureFlags(true, false))
        assertEquals(0x8000.toShort(), progressivePictureFlags(false, true))
        assertEquals(0x8001.toShort(), progressivePictureFlags(true, true))
    }

    @Test fun nativeUnitAdmissionWaitsForEveryPictureInTheUnit() {
        assertFalse(progressiveUnitReady(0, 0))
        assertTrue(progressiveUnitReady(0, 1))
        for (ordinal in 1..511) {
            assertFalse(progressiveUnitReady(ordinal, ordinal * 8))
            assertTrue(progressiveUnitReady(ordinal, ordinal * 8 + 1))
        }
    }

    private fun view(parent:ByteArray,release:()->Unit={}):ProgressiveCmafView{
        val count=(parent.size-148)/3
        val desc=ByteBuffer.allocate(8+count*124).putInt(count).putInt(148)
        repeat(count){i->desc.putInt(116).putInt(3).put(ByteArray(116){(i+1).toByte()})}
        return ProgressiveCmafView(parent.size,desc.array(),{dst,off,start,n->parent.copyInto(dst,off,start,start+n)},release)
    }
    private fun parent()=ByteArray(157){it.toByte()}
    private fun unit(parent:ByteArray,index:Int)=HeapFragmentLease.take(ByteArray(119){(index+1).toByte()}.apply{
        parent.copyInto(this,116,148+index*3,151+index*3)
    })
    @Test fun stalledHashCannotBlockEarlyReadOrPublishAfterClose(){
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{})
        assertTrue(read.offer(0,unit(parent(),0)))
        val entered=java.util.concurrent.CountDownLatch(1)
        val resume=java.util.concurrent.CountDownLatch(1)
        val lease=unit(parent(),1)
        val stalled=object:FragmentReadLease by lease {
            override fun readTo(target:ByteArray,offset:Int,start:Int,count:Int){
                entered.countDown()
                check(resume.await(10,java.util.concurrent.TimeUnit.SECONDS))
                lease.readTo(target,offset,start,count)
            }
        }
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val offer=pool.submit<Boolean>{ read.offer(1,stalled) }
            assertTrue(entered.await(3,java.util.concurrent.TimeUnit.SECONDS))
            val consume=pool.submit<Int>{ read.read(ByteArray(119),0,119).also { read.close() } }
            assertEquals(119,consume.get(3,java.util.concurrent.TimeUnit.SECONDS).toInt())
            resume.countDown()
            assertFalse(offer.get(3,java.util.concurrent.TimeUnit.SECONDS))
        } finally { resume.countDown(); pool.shutdownNow(); read.close(); lease.close() }
    }

    @Test fun successiveUnitsReadBeforeFullParentWithoutRepeatingSamples(){
        val parent=parent()
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{fail("Unexpected poison")})
        assertTrue(read.offer(0,unit(parent,0)))
        assertEquals(-1L,read.openLength())
        val actual=ByteArray(357)
        assertEquals(119,read.read(actual,0,actual.size))
        assertTrue(read.offer(1,unit(parent,1)))
        assertEquals(119,read.read(actual,119,238))
        read.finish(view(parent))
        assertEquals(119,read.read(actual,238,119))
        assertEquals(-1,read.read(actual,0,1))
        repeat(3){i->assertArrayEquals(parent.copyOfRange(148+i*3,151+i*3),actual.copyOfRange(i*119+116,(i+1)*119))}
        read.close()
    }
    @Test fun coldHandoffDistinguishesQueuedUnitFromCompletedParent() {
        val parent = parent()
        val reader = ProgressiveCmafLocalRead(1, 1, 0, -1, { true }, { fail("Unexpected poison") })
        reader.use {
            assertNull(reader.preparedTransfer())
            assertTrue(reader.offer(0, unit(parent, 0)))
            assertEquals(ProgressiveCmafLocalRead.PreparedTransfer.QUEUED_NATIVE_UNIT, reader.preparedTransfer())
            assertTrue(reader.finish(view(parent)))
            assertEquals(ProgressiveCmafLocalRead.PreparedTransfer.VALIDATED_PARENT, reader.preparedTransfer())
        }
        assertNull(reader.preparedTransfer())
    }

    @Test fun movingCutKeepsIncumbentUntilTwoUnitsAndWithdrawsOnTailFailure() {
        val parent = parent()
        ProgressiveCmafLocalRead(1, 1, 0, -1, { true }, {}, saveRetry = { true }).use { read ->
            assertTrue(read.offer(0, unit(parent, 0)))
            assertNull(read.preparedTransfer(minimumUnits = 2))
            assertTrue(read.offer(1, unit(parent, 1)))
            assertEquals(-1L, read.openLength(minimumUnits = 2))
            assertEquals(ProgressiveCmafLocalRead.PreparedTransfer.QUEUED_NATIVE_UNIT,
                read.preparedTransfer(minimumUnits = 2))
            assertFalse(read.tailFits(400L, 50.0, 5_000L))
            read.observeTail(170L, 5_000L)
            assertTrue(read.tailFits(400L, 50.0, 5_000L))
            assertFalse(read.tailFits(400L, 50.0, 5_500L))
            read.fail(IOException("fixture tail disconnected"))
            assertNull(read.preparedTransfer(minimumUnits = 2))
            assertFalse(read.tailFits(400L, 50.0, 5_000L))
        }
    }

    @Test fun movingPreflightWaitsForTailOfTheSameProducer() {
        val parent = parent()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            ProgressiveCmafLocalRead(1, 1, 0, -1, { true }, {}).use { reader ->
                assertTrue(reader.offer(0, unit(parent, 0)))
                assertTrue(reader.offer(1, unit(parent, 1)))
                val waiting = java.util.concurrent.CountDownLatch(1)
                val result = executor.submit<Boolean> {
                    reader.awaitMovingPrefix(50.0, { 5_000L }) {
                        waiting.countDown()
                        400L
                    }
                }
                assertTrue(waiting.await(2, java.util.concurrent.TimeUnit.SECONDS))
                assertFalse(result.isDone)
                reader.observeTail(170L, 5_000L)
                assertTrue(result.get(2, java.util.concurrent.TimeUnit.SECONDS))
            }
            ProgressiveCmafLocalRead(1, 1, 0, -1, { true }, {}).use { reader ->
                assertTrue(reader.offer(0, unit(parent, 0)))
                val result = executor.submit<Boolean> {
                    reader.awaitMovingPrefix(50.0, { 5_000L }) { null }
                }
                assertTrue(reader.finish(view(parent)))
                assertFalse(result.get(2, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(ProgressiveCmafLocalRead.PreparedTransfer.VALIDATED_PARENT, reader.preparedTransfer())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun retryRangeUsesSameByteRepresentation(){
        val parent=parent()
        val read=ProgressiveCmafLocalRead(1,1,119,-1,{true},{fail("Unexpected poison")})
        unit(parent,0).use{assertFalse(read.offer(0,it))}
        read.finish(view(parent))
        assertEquals(238L,read.openLength())
        val result=ByteArray(119)
        assertEquals(119,read.read(result,0,119))
        assertEquals(2,result[0].toInt())
        assertArrayEquals(parent.copyOfRange(151,154),result.copyOfRange(116,119))
        read.close()
    }
    @Test fun consumedUnitDisagreementFailsClosed(){
        var poisoned=false
        val parent=parent()
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{poisoned=true})
        assertTrue(read.offer(0,unit(parent,0)))
        assertTrue(read.offer(1,HeapFragmentLease.take(ByteArray(119){9})))
        assertEquals(119,read.read(ByteArray(119),0,119))
        assertEquals(119,read.read(ByteArray(119),0,119))
        read.finish(view(parent))
        try{read.openLength();fail("Mismatch accepted")}catch(expected:IOException){}
        assertTrue(poisoned)
        read.close()
    }
    @Test fun cancellationReleasesViewExactlyOnce(){
        var releases=0
        val view=view(parent()){releases++}
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{fail("Unexpected poison")})
        read.finish(view)
        read.close();read.close();view.close()
        assertEquals(1,releases)
    }
    @Test fun cancelledConsumedPrefixRequiresFreshGeneration(){
        var poisoned=false
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{poisoned=true})
        assertTrue(read.offer(0,unit(parent(),0)))
        assertEquals(5,read.read(ByteArray(5),0,5))
        read.close()
        assertTrue(poisoned)
    }
    @Test fun transientFailureResumesAtExactConsumedByteAfterParentProof(){
        val parent=parent()
        val ledger=ProgressiveRetryLedger()
        val first=ProgressiveCmafLocalRead(1,1,0,-1,{true},{fail("Unexpected poison")},
            saveRetry={ledger.store(1,1,it)})
        assertTrue(first.offer(0,unit(parent,0)))
        val consumed=ByteArray(119)
        assertEquals(119,first.read(consumed,0,119))
        first.fail(IOException("transport interrupted"))
        try{first.openLength();fail("Expected failure")}catch(e:ArchiveVodMediaException){assertTrue(e.retryable)}
        first.close()
        val retry=ProgressiveCmafLocalRead(1,1,119,-1,{true},{fail("Unexpected poison")},
            retryProofs=ledger.take(1,1),saveRetry={ledger.store(1,1,it)})
        assertFalse(retry.canOffer())
        assertTrue(retry.finish(view(parent)))
        assertEquals(238L,retry.openLength())
        val rest=ByteArray(238)
        assertEquals(238,retry.read(rest,0,238))
        assertEquals(-1,retry.read(rest,0,1))
        assertArrayEquals(parent.copyOfRange(151,154),rest.copyOfRange(116,119))
        retry.close()
        ledger.clear()
    }
    @Test fun retryRejectsChangedParentAndDoesNotResume(){
        val parent=parent()
        val ledger=ProgressiveRetryLedger()
        val first=ProgressiveCmafLocalRead(1,1,0,-1,{true},{fail("Unexpected poison")},
            saveRetry={ledger.store(1,1,it)})
        assertTrue(first.offer(0,unit(parent,0)))
        assertEquals(119,first.read(ByteArray(119),0,119))
        first.close()
        var poisoned=false
        val retry=ProgressiveCmafLocalRead(1,1,119,-1,{true},{poisoned=true},
            retryProofs=ledger.take(1,1),saveRetry={ledger.store(1,1,it)})
        parent[148]=0
        assertFalse(retry.finish(view(parent)))
        try{retry.openLength();fail("Changed parent accepted")}catch(e:ArchiveVodMediaException){assertFalse(e.retryable)}
        assertTrue(poisoned)
        retry.close();ledger.clear()
    }
    @Test fun cancellationAndOutOfOrderRejectPublication(){
        var current=true
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{current},{fail("Unexpected poison")})
        unit(parent(),1).use{assertFalse(read.offer(1,it))}
        current=false
        unit(parent(),0).use{assertFalse(read.offer(0,it))}
        try{read.openLength();fail("Stale generation accepted")}catch(expected:IOException){}
        read.close()
    }
    @Test fun firstFrameEvidenceRequiresActualRenderAndFinalProof(){
        val result=mutableListOf<Boolean>()
        val evidence=ProgressiveFirstFrameEvidence{_,_,_,early->result.add(early)}
        evidence.read(100)
        evidence.rendered(150)
        evidence.received(200)
        assertTrue(result.isEmpty())
        evidence.validated()
        evidence.validated()
        assertEquals(listOf(true),result)
        val late=ProgressiveFirstFrameEvidence{_,_,_,early->result.add(early)}
        late.read(100);late.received(200);late.validated();late.rendered(201)
        assertEquals(listOf(true,false),result)
        val stale=ProgressiveFirstFrameEvidence{_,_,_,early->result.add(early)}
        stale.rendered(90);stale.read(100);stale.received(200);stale.validated()
        assertEquals(listOf(true,false),result)
        stale.rendered(150)
        assertEquals(listOf(true,false,true),result)
    }
    @Test fun staleRenderCannotHideAValidFrameWhileWaitingForParentProof() {
        val result = mutableListOf<Long>()
        val evidence = ProgressiveFirstFrameEvidence { _, _, at, _ -> result.add(at) }
        evidence.rendered(90)
        evidence.read(100)
        evidence.rendered(150)
        evidence.received(200)
        assertTrue(result.isEmpty())
        evidence.validated()
        assertEquals(listOf(150L), result)
    }

    @Test fun coldInitializerMustSucceedBeforeFirstUnitReady(){
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{fail("Unexpected poison")})
        unit(parent(),0).use{assertFalse(read.offer(0,it){false})}
        assertFalse(read.ready)
        assertTrue(read.offer(0,unit(parent(),0)){true})
        assertTrue(read.ready)
        read.close()
    }

    @Test fun continuousEglObservationDoesNotCountAsMedia3FirstFrameAndRequiresParentProof() {
        val codec=mutableListOf<Boolean>()
        val egl=mutableListOf<Boolean>()
        val evidence=ProgressiveGroupFrameEvidence(
            {_,_,_,early->codec.add(early)},{_,_,_,early->egl.add(early)})
        evidence.read(100)
        evidence.eglObserved(130)
        evidence.received(200)
        assertTrue(egl.isEmpty())
        evidence.validated()
        assertEquals(listOf(true),egl)
        assertTrue(codec.isEmpty())
        evidence.codecRendered(210)
        assertEquals(listOf(false),codec)
    }
}
