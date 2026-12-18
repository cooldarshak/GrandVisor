package app.grandvisor

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PlanVExportWorkerTest {
    @Test fun timedOutUninterruptibleProviderKeepsSingleSlotUntilLateCompletion(){
        val worker=PlanVExportWorker { System.nanoTime()/1_000_000 }
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val done=CountDownLatch(1)
        val result=worker.execute(System.nanoTime()/1_000_000+100) {
            entered.countDown()
            while(true)try { if(release.await(1,TimeUnit.SECONDS))break } catch (_:InterruptedException) { }
            done.countDown()
        }
        assertTrue(entered.await(1,TimeUnit.SECONDS));assertEquals(PlanVExportWorker.Result.TIMEOUT,result)
        assertEquals(PlanVExportWorker.Result.BUSY,worker.execute(System.nanoTime()/1_000_000+100){fail("Concurrent export")})
        release.countDown();assertTrue(done.await(1,TimeUnit.SECONDS))
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1)
        var next=PlanVExportWorker.Result.BUSY
        while(next==PlanVExportWorker.Result.BUSY && System.nanoTime()<until) {
            next=worker.execute(System.nanoTime()/1_000_000+100){}
            if(next==PlanVExportWorker.Result.BUSY)Thread.yield()
        }
        assertEquals(PlanVExportWorker.Result.COMPLETE,next)
    }
    @Test fun alreadyExpiredDeadlineNeverStartsProvider(){
        val worker=PlanVExportWorker { 100L };var invoked=false
        assertEquals(PlanVExportWorker.Result.TIMEOUT,worker.execute(100){invoked=true});assertFalse(invoked)
    }
}
