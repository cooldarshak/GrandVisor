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
    // One terminal event per lane plus at most one pending clock refresh.
    // Keep the queue independent of the retirement latch: cancelling a task
    // wakes the consumer even if the socket has not unwound yet.
    private val finished=ArrayBlockingQueue<() -> Pair<Int,T>?>(count + 1)
    private val refreshQueued = java.util.concurrent.atomic.AtomicBoolean()
    fun capacityChanged() {
        if (refreshQueued.compareAndSet(false, true)) check(finished.offer {
            refreshQueued.set(false)
            null
        })
    }
    private val tasks=ArrayList<FutureTask<Pair<Int,T>>>(count)
    private val states=AtomicIntegerArray(count)
    private val exited=CountDownLatch(count)
    private var sealed=false
    private var localResults=0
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
                check(finished.offer { get() })
            }
        }
        tasks.add(task)
        try{lane.execute(task)}catch(error:RuntimeException){
            task.cancel(false)
            throw error
        }
    }
    /** The preparation caller already inspected a cache hit. Record it
     * with the same source ordering and retirement accounting as a worker. */
    @Synchronized fun completeLocal(index:Int, value:T) {
        check(!sealed)
        require(index in 0 until count && states.compareAndSet(index,NEW,EXITED))
        localResults++
        exited.countDown()
        check(finished.offer { index to value })
    }
    fun awaitAll(recheckWorkers:(()->Int)?=null,remainingNs:()->Long):List<T> =
        collect(recheckWorkers, false, remainingNs)

    // A moving edit already samples the incumbent clock and reserve. Reuse
    // those observations instead of running a second periodic worker poll.
    fun awaitChanges(recheckWorkers:()->Int,remainingNs:()->Long):List<T> =
        collect(recheckWorkers, true, remainingNs)

    private fun collect(recheckWorkers:(()->Int)?, signalled:Boolean, remainingNs:()->Long):List<T>{
        check(tasks.size+localResults==count)
        val results=HashMap<Int,T>(count)
        while(results.size<count){
            var completed=finished.poll()
            if(completed==null){
                val remaining=remainingNs()
                val adjust=remaining>0L && recheckWorkers!=null && lane.queue.isNotEmpty() && !lane.isShutdown
                if(adjust){
                    val desired=checkNotNull(recheckWorkers).invoke().coerceIn(1,lane.maximumPoolSize)
                    if(desired!=lane.corePoolSize) lane.corePoolSize=desired
                }
                // Admission may itself take time. Never extend the deadline,
                // and drain a result already enqueued on the final wake.
                val left=if(adjust) minOf(remaining,remainingNs()) else remaining
                val wait=if(adjust && !signalled) minOf(left,50_000_000L) else left
                if(wait>0L) completed=finished.poll(wait,TimeUnit.NANOSECONDS)
                if(completed==null && wait<left) continue
                if(completed==null) completed=finished.poll()
                    ?: throw TimeoutException("Archive group deadline expired")
            }
            val (index,value)=checkNotNull(completed).invoke() ?: continue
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
