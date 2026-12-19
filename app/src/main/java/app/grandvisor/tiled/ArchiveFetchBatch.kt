package app.grandvisor.tiled

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicIntegerArray

/** Completion order for latency, source order for composition. The exact
 * cancellable task is enqueued, so canceled queued work can be purged.
 * FutureTask.done on cancellation is NOT proof the producer has exited. */
internal class ArchiveFetchBatch<T:Any>(private val lane:ThreadPoolExecutor, private val count:Int){
    init { require(count>0) }
    private val finished=ArrayBlockingQueue<FutureTask<Pair<Int,T>>>(count)
    private val tasks=ArrayList<FutureTask<Pair<Int,T>>>(count)
    private val states=AtomicIntegerArray(count)
    private val exited=CountDownLatch(count)
    private var sealed=false
    private companion object {const val NEW=0;const val QUEUED=1;const val RUNNING=2;const val EXITED=3}

    private fun retire(index:Int,prior:Int) {
        if(states.compareAndSet(index,prior,EXITED))exited.countDown()
    }

    @Synchronized fun submit(index:Int, load:()->T){
        check(!sealed)
        require(index in 0 until count && states.compareAndSet(index,NEW,QUEUED))
        val task=object:FutureTask<Pair<Int,T>>(Callable{
            // Cancellation can win between FutureTask entering run() and the
            // callable actually acquiring the byte/network producer.
            if(!states.compareAndSet(index,QUEUED,RUNNING))throw CancellationException("Archive fetch retired")
            try{index to load()}finally{retire(index,RUNNING)}
        }){
            override fun done(){
                if(isCancelled)retire(index,QUEUED)
                check(finished.offer(this))
            }
        }
        tasks.add(task)
        try{lane.execute(task)}catch(error:RuntimeException){
            task.cancel(false)
            throw error
        }
    }
    // An initial limit can reflect unrelated programme reads that finish
    // while this batch is queued. Recheck on the waiting thread, including
    // when the only running camera worker is blocked in a socket read.
    fun awaitAll(recheckWorkers:(()->Int)?=null,remainingNs:()->Long):List<T>{
        check(tasks.size==count)
        val results=HashMap<Int,T>(count)
        repeat(count){
            var completed:FutureTask<Pair<Int,T>>?=null
            while(completed==null){
                val remaining=remainingNs()
                if(remaining<=0L)throw TimeoutException("Archive group deadline expired")
                val adjust=recheckWorkers!=null && lane.queue.isNotEmpty() && !lane.isShutdown
                if(adjust){
                    val desired=checkNotNull(recheckWorkers).invoke().coerceIn(1,lane.maximumPoolSize)
                    if(desired!=lane.corePoolSize) lane.corePoolSize=desired
                }
                val wait=if(adjust) minOf(remaining,50_000_000L) else remaining
                completed=finished.poll(wait,TimeUnit.NANOSECONDS)
                if(completed==null && wait==remaining)
                    throw TimeoutException("Archive parallel feed capture exceeded its shared deadline")
            }
            val (index,value)=completed.get()
            check(results.put(index,value)==null)
        }
        return List(count){results.getValue(it)}
    }
    @Synchronized fun cancel(){
        if(sealed)return
        sealed=true
        tasks.forEach{it.cancel(true)}
        for(i in 0 until count)retire(i,NEW)
        lane.purge()
    }
    /** A bounded actual callable-exit receipt, not a socket close attestation.
     * Never manufacture retirement from a cancelled FutureTask. */
    fun awaitWorkerExit(remainingNs:Long):Boolean {
        if(exited.count==0L)return true
        if(remainingNs<=0L || Thread.currentThread().isInterrupted)return false
        return try{exited.await(remainingNs,TimeUnit.NANOSECONDS)}
        catch(_:InterruptedException){Thread.currentThread().interrupt();false}
    }
    fun outstandingWorkers():Long=exited.count
}
