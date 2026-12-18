package app.grandvisor

import java.security.MessageDigest
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Replay the publication of a bounded clear video sample at its actual media clock.
 * Container metadata remains seekable. Payload bytes become available in decode
 * order even for B frames. Each engine gets a fresh clock and the same schedule.
 * This tests live-edge delivery, never provider live ABR or DRM.
 */
internal class ReplayPublication(index: ReplayBufferWindow.Index) {
    private val ends=index.ends().copyOf()
    private val start=index.start()
    val size=index.size()
    private val releases=LongArray(ends.size)
    val scheduleSha256:String
    val durationUs:Long get()=releases.last()
    private val epoch=AtomicLong()
    private val moving=AtomicLong()
    private val blocked=AtomicLong()
    private val afterMotion=AtomicLong()
    private val sent=AtomicLong()
    private val first=AtomicLong()
    private val last=AtomicLong()
    private val ranges=java.util.TreeMap<Long,Long>()
    private val completed=AtomicLong()
    val mediaBytes:Long get()=ends.last()-start

    init {
        require(size in 1..32_000_000 && start in 0 until size)
        val times=index.times()
        require(ends.size in 2..1200 && times.size==ends.size)
        val identity=ByteBuffer.allocate(16+16*ends.size).putLong(size).putLong(start)
        var high=0L
        for(i in ends.indices) {
            require(ends[i]>(if(i==0)start else ends[i-1]) && ends[i]<=size)
            require(times[i] in 0..60_000_000)
            high=maxOf(high,times[i]-times.first())
            // Publish 250 ms batches with one second of initial material.
            releases[i]=maxOf(0L,(high/250_000L)*250_000L-750_000L)
            identity.putLong(ends[i]).putLong(releases[i])
        }
        require(durationUs in 1_000_000..10_000_000)
        scheduleSha256=MessageDigest.getInstance("SHA-256").digest(identity.array())
            .joinToString("") { "%02x".format(it) }
    }

    fun motion() { moving.compareAndSet(0,System.nanoTime()) }

    /** Origin worker only. Never sleep while holding a delivery or player lock. */
    fun permitted(offset:Long,length:Int):Int {
        require(length>0 && offset>=0 && offset+length<=size)
        if(offset<start)return minOf(length.toLong(),start-offset).toInt()
        if(offset>=ends.last())return length
        val index=ends.binarySearch(offset).let { if(it>=0)it+1 else -it-1 }
        epoch.compareAndSet(0,System.nanoTime())
        val deadline=epoch.get()+releases[index]*1000
        val before=System.nanoTime()
        if(deadline>before) {
            var wait=deadline-before
            while(wait>0) {
                TimeUnit.NANOSECONDS.sleep(wait)
                wait=deadline-System.nanoTime()
            }
            blocked.addAndGet(System.nanoTime()-before)
            if(moving.get() in 1..deadline) afterMotion.incrementAndGet()
        }
        var end=index
        while(end+1<ends.size && releases[end+1]==releases[index] && ends[end]<offset+length)end++
        return minOf(length.toLong(),ends[end]-offset).toInt()
    }

    // Called only after a successful write. Count the contiguous prefix once,
    // independently of retried ranges or tail probes.
    fun delivered(offset:Long,length:Int) {
        if(offset<start || offset>=ends.last())return
        val now=System.nanoTime()
        first.compareAndSet(0,now)
        last.set(now)
        var left=offset
        var right=offset+length
        val lower=ranges.floorEntry(left)
        if(lower!=null && lower.value>=left) {
            left=lower.key
            right=maxOf(lower.value,right)
            ranges.remove(left)
        }
        while(true) {
            val next=ranges.ceilingEntry(left) ?: break
            if(next.key>right)break
            right=maxOf(right,next.value)
            ranges.remove(next.key)
        }
        ranges[left]=right
        if(left==start)sent.set(right-start)
        if(sent.get()==mediaBytes)completed.compareAndSet(0,now)
    }

    fun afterFinalRelease(ns:Long)=epoch.get()!=0L && ns>=epoch.get()+durationUs*1000L

    fun receipt():LongArray {
        val base=epoch.get()
        fun elapsed(ns:Long)=if(base==0L || ns<base)-1L else (ns-base)/1000
        return longArrayOf(sent.get(),blocked.get()/1000,afterMotion.get(),elapsed(moving.get()),
            elapsed(completed.get()),elapsed(first.get()),elapsed(last.get()))
    }
}
