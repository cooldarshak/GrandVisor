package app.grandvisor.tiled

import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test

class ArchiveFetchBatchTest {
    private fun lane()=ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(4))
    @Test fun cancelledFutureIsNotActualProducerExitAndQueuedWorkNeverStarts(){
        val pool=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(4))
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val batch=ArchiveFetchBatch<String>(pool,3)
        val queued=java.util.concurrent.atomic.AtomicBoolean(false)
        try{
            batch.submit(0){
                entered.countDown()
                // Model a transport that has not actually returned from its
                // close/read despite an interrupt request.
                while(release.count>0)try{release.await()}catch(_:InterruptedException){}
                "closed"
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            batch.submit(1){queued.set(true);"unexpected"}
            batch.cancel()
            assertEquals(1L,batch.outstandingWorkers())
            assertFalse(batch.awaitWorkerExit(TimeUnit.MILLISECONDS.toNanos(20)))
            assertFalse(queued.get())
            release.countDown()
            assertTrue(batch.awaitWorkerExit(TimeUnit.SECONDS.toNanos(2)))
            assertEquals(0L,batch.outstandingWorkers())
            assertFalse(queued.get())
        }finally{batch.cancel();release.countDown();pool.shutdownNow()}
    }

    @Test fun fastFailureDoesNotWaitForEarlierBlockedSource(){
        val pool=lane()
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val batch=ArchiveFetchBatch<String>(pool,2)
        try{
            batch.submit(0){entered.countDown();release.await(); "slow"}
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            batch.submit(1){throw java.io.IOException("fixture")}
            val failure=assertThrows(ExecutionException::class.java){
                batch.awaitAll{TimeUnit.SECONDS.toNanos(2)}
            }
            assertTrue(failure.cause is java.io.IOException)
            assertEquals(1L,release.count)
        }finally{batch.cancel();release.countDown();pool.shutdownNow()}
    }
    @Test fun prioritizedSubmissionKeepsOriginalIndexes(){
        val pool=lane()
        val batch=ArchiveFetchBatch<String>(pool,3)
        try{
            batch.submit(2){"two"}
            batch.submit(0){"zero"}
            assertThrows(IllegalArgumentException::class.java){batch.submit(0){"duplicate"}}
            batch.submit(1){"one"}
            assertEquals(listOf("zero","one","two"),batch.awaitAll{TimeUnit.SECONDS.toNanos(2)})
        }finally{batch.cancel();pool.shutdownNow()}
    }
    @Test fun outputKeepsSourceOrderRatherThanCompletionOrder(){
        val pool=lane()
        val release=CountDownLatch(1)
        val batch=ArchiveFetchBatch<String>(pool,3)
        try{
            batch.submit(0){release.await();"zero"}
            batch.submit(1){release.countDown();"one"}
            batch.submit(2){"two"}
            assertEquals(listOf("zero","one","two"),batch.awaitAll{TimeUnit.SECONDS.toNanos(2)})
        }finally{batch.cancel();release.countDown();pool.shutdownNow()}
    }
}
