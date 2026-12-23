package app.grandvisor.tiled

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ArchiveAheadFetchTest{
    private class Lease(val count:AtomicInteger):AutoCloseable{
        override fun close(){count.incrementAndGet()}
    }
    private fun pool()=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(2))
    @Test fun exactGroupTransfersOnlyOneOwner(){
        val lane=pool();val ahead=ArchiveAheadFetch<Lease>();val count=AtomicInteger()
        try{
            assertTrue(ahead.start(2,7,lane){Lease(count)})
            assertFalse(ahead.start(3,7,lane){Lease(count)})
            lane.submit {}.get(2,TimeUnit.SECONDS)
            assertTrue(ahead.ready(2,7))
            assertFalse(ahead.ready(2,8))
            assertFalse(ahead.ready(3,7))
            assertNull(ahead.take(2,8,TimeUnit.SECONDS.toNanos(1)))
            val lease=ahead.take(2,7,TimeUnit.SECONDS.toNanos(2))!!
            assertFalse(ahead.hasWork())
            assertFalse(ahead.ready(2,7))
            ahead.cancel()
            assertEquals(0,count.get())
            lease.close()
            assertEquals(1,count.get())
            val totals = ahead.lookupTotals()
            assertEquals(1L, totals["STARTED"])
            assertEquals(1L, totals["BUSY"])
            assertEquals(1L, totals["NO_EXACT_TARGET"])
            assertEquals(1L, totals["PRODUCED"])
            assertEquals(1L, totals["TRANSFERRED"])
            assertEquals(0L, totals["DISCARDED_PRODUCED"])
        }finally{ahead.cancel();lane.shutdownNow()}
    }
    @Test fun exactMandatoryDemandPromotesBeforeWaitingAndRetiresWithTruthfulReceipt(){
        val lane=pool();val ahead=ArchiveAheadFetch<Lease>();val count=AtomicInteger()
        val entered=CountDownLatch(1);val finish=CountDownLatch(1)
        val receipt=java.util.concurrent.atomic.AtomicReference<app.grandvisor.OptionalGroupReceipt>()
        try {
            assertTrue(ahead.start(3,8,lane){owner ->
                receipt.set(owner);entered.countDown();finish.await()
                assertTrue(owner.isPromoted())
                Lease(count)
            })
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertFalse(ahead.ready(3,8))
            assertFalse(ahead.promoteExact(3,9))
            assertFalse(receipt.get().isPromoted())
            assertTrue(ahead.promoteExact(3,8))
            assertTrue(receipt.get().isPromoted())
            finish.countDown()
            ahead.take(3,8,TimeUnit.SECONDS.toNanos(2))!!.close()
            assertEquals(1L,ahead.lookupTotals()["PROMOTED"])
            assertFalse(receipt.get().expectedRetired("INTERRUPTED_IO"))
            assertEquals(1,count.get())
        }finally{finish.countDown();ahead.cancel();lane.shutdownNow()}
    }
    @Test fun cancellationRetiresLateProducerWithoutPublishing(){
        val lane=pool();val ahead=ArchiveAheadFetch<Lease>();val count=AtomicInteger()
        val entered=CountDownLatch(1);val finish=CountDownLatch(1)
        try{
            assertTrue(ahead.start(1,1,lane){
                entered.countDown()
                try{finish.await()}catch(_:InterruptedException){}
                Lease(count)
            })
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            ahead.cancelUnless(1,2)
            finish.countDown()
            lane.shutdown()
            assertTrue(lane.awaitTermination(2,TimeUnit.SECONDS))
            assertNull(ahead.take(1,1,TimeUnit.SECONDS.toNanos(1)))
            assertEquals(1,count.get())
            assertEquals(1L, ahead.lookupTotals()["RETIRED"])
            assertEquals(1L, ahead.lookupTotals()["DISCARDED_PRODUCED"])
            assertEquals(0L, ahead.lookupTotals()["TRANSFERRED"])
        }finally{ahead.cancel();finish.countDown();lane.shutdownNow()}
    }
    @Test fun failedOptionalFetchFallsBackWithoutPoisoningTarget(){
        val lane=pool();val ahead=ArchiveAheadFetch<Lease>();val count=AtomicInteger()
        try{
            assertTrue(ahead.start(4,0,lane){throw java.io.IOException("fixture")})
            assertNull(ahead.take(4,0,TimeUnit.SECONDS.toNanos(2)))
            assertTrue(ahead.start(4,0,lane){Lease(count)})
            ahead.take(4,0,TimeUnit.SECONDS.toNanos(2))!!.close()
            assertEquals(1,count.get())
        }finally{ahead.cancel();lane.shutdownNow()}
    }
}
