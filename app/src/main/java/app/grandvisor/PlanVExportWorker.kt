package app.grandvisor

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One process-owned, zero-queue export worker. A blocked provider retains the
 * sole slot even after timeout; late success is reconciled by exact-content
 * lookup on retry. Never use this worker to mutate checkpoint state. */
internal class PlanVExportWorker(private val nowMs:()->Long) {
    enum class Result { COMPLETE, TIMEOUT, BUSY, FAILED }
    private val executor=ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,SynchronousQueue(),{ task ->
        Thread(task,"PitwallTransportExport").apply{isDaemon=true}
    },ThreadPoolExecutor.AbortPolicy())
    fun execute(deadlineMs:Long, action:()->Unit):Result {
        val remaining=deadlineMs-nowMs()
        if(remaining<=0)return Result.TIMEOUT
        val future=try { executor.submit(Callable { action() }) } catch (_:RejectedExecutionException) { return Result.BUSY }
        return try {
            val wait=deadlineMs-nowMs()
            if(wait<=0) { future.cancel(true);Result.TIMEOUT }
            else { future.get(wait,TimeUnit.MILLISECONDS);Result.COMPLETE }
        } catch (_:TimeoutException) { future.cancel(true);Result.TIMEOUT }
        catch (_:InterruptedException) { future.cancel(true);Thread.currentThread().interrupt();Result.FAILED }
        catch (_:ExecutionException) { Result.FAILED }
    }
    companion object { val process by lazy { PlanVExportWorker { android.os.SystemClock.elapsedRealtime() } } }
}
