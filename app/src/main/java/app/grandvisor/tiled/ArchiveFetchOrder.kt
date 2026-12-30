package app.grandvisor.tiled

import kotlin.math.ceil

/** Schedule long transfers first within the existing bounded worker pool.
 * Throughput samples are per source and never influence rendition selection,
 * timeout, decoder count or the output order. */
internal class ArchiveFetchOrder(private val count:Int){
    init{require(count>0)}
    private val rates=DoubleArray(count)
    private val samples=IntArray(count)
    private val slowerRates=DoubleArray(count)
    @Synchronized fun observe(index:Int,bytes:Int,elapsedMs:Long){
        if(index !in 0 until count||bytes<=0||elapsedMs<=0||elapsedMs>60_000)return
        val sample=bytes.toDouble()/elapsedMs
        rates[index]=if(rates[index]>0)rates[index]*0.75+sample*0.25 else sample
        slowerRates[index] = if (slowerRates[index] > 0) minOf(sample, slowerRates[index]*0.85 + sample*0.15)
            else sample
        samples[index] = (samples[index]+1).coerceAtMost(3)
    }

    /** Estimate the remaining group's deadline from this graph's measured
     * lanes. Missing samples leave the existing cold-start policy in charge. */
    @Synchronized fun upperForecastMs(sizes: LongArray, bitrates: IntArray, durationUs: Long,
                                      local: Set<Int>, workers: Int): Long? {
        require(sizes.size == count && bitrates.size == count && workers > 0)
        if (durationUs <= 0) return null
        val remaining = (0 until count).filterNot(local::contains)
        if (remaining.isEmpty()) return 0L
        if (remaining.any { samples[it] < 3 || sizes[it] <= 0 && bitrates[it] <= 0 }) return null
        val work = remaining.map { i ->
            val bytes = if (sizes[i] > 0) sizes[i].toDouble()
                else bitrates[i].toDouble()*durationUs/8_000_000.0*1.25
            ceil(bytes/slowerRates[i]).toLong().coerceIn(1L,6_000L)
        }.sortedDescending()
        val lanes = LongArray(minOf(workers, work.size))
        for (ms in work) {
            val next = lanes.indices.minBy { lanes[it] }
            lanes[next] = (lanes[next]+ms).coerceAtMost(6_000L)
        }
        return (lanes.max()+100L).coerceAtMost(6_000L)
    }
    @Synchronized fun order(declaredBytes:LongArray,bitrate:IntArray,durationUs:Long,local:Set<Int> = emptySet(),incoming:Set<Int> = emptySet()):List<Int>{
        require(declaredBytes.size==count&&bitrate.size==count)
        val known=rates.filter{it>0}
        val fallback=if(known.isEmpty())1.0 else known.average()
        val cost=DoubleArray(count){i->
            val bytes=declaredBytes[i].takeIf{it>0}?.toDouble()
                ?: if(bitrate[i]>0&&durationUs>0)bitrate[i].toDouble()*durationUs/8_000_000.0 else 0.0
            bytes/(rates[i].takeIf{it>0}?:fallback)
        }
        // Let network requests overlap cache copying and inspection. Keep
        // a single new camera first. On a larger edit an uncached retained
        // lane can block the same cut, so compare their transfer costs.
        return (0 until count).sortedWith(compareBy<Int> { it in local }
            .thenBy { incoming.size == 1 && it !in incoming }
            .thenByDescending { cost[it] }
            .thenBy { it !in incoming }
            .thenBy { it })
    }
}

/** Cross-camera comparison only. No paths, credentials, bodies or readiness
 * claims. Keep the most recent complete reads from this replay generation. */
internal class ArchiveOriginRunway {
    private class Sample(val origin:String,val network:Any,val bytes:Int,val ms:Long,val at:Long)
    private val history=ArrayDeque<Sample>(24)

    @Synchronized fun observe(origin:String,network:Any,bytes:Int,ms:Long,at:Long) {
        if (origin.isBlank() || bytes !in 1..8*1024*1024 || ms !in 1..60_000) return
        if (history.size==24) history.removeFirst()
        history.addLast(Sample(origin,network,bytes,ms,at))
    }

    // Do not scale connection setup time down for smaller requests. Require
    // comparable sizes so tiny ranged requests cannot predict a whole GOP.
    @Synchronized fun estimate(origin:String,network:Any,bytes:Long,now:Long):Long? {
        if (bytes !in 1L..8L*1024*1024) return null
        val costs=history.mapNotNull {
            if (now-it.at !in 0..12_000 || it.network!=network || it.origin!=origin ||
                bytes*2<it.bytes || bytes>2L*it.bytes) null
            else maxOf(it.ms,(it.ms*bytes+it.bytes-1)/it.bytes)
        }.sorted()
        if (costs.size<3) return null
        return costs[(3*costs.size-1)/4]
    }
}

/** Diagnostics only. Compare each existing threshold against the same
 * immutable sample. A missing observation has no vote in either direction. */
internal object CameraAdmissionComparison {
    private val floors=longArrayOf(4000,6000,8000,9000,12000)
    data class Result(val passedFloors:Long,val consumedMs:Long,val verdict:Long)
    fun evaluate(reserve:Long, speed:Float, measuredMs:Long?, availableMs:Long,
                 unread:Boolean, thermal:Int, memoryPressure:Boolean?, programme:Int,
                 workers:Int, missing:Int):Result {
        val mask=if (reserve<0) -1L else floors.foldIndexed(0L) { bit,m,floor ->
            if (reserve>=floor) m or (1L shl bit) else m
        }
        if (measuredMs==null || measuredMs !in 0..120000L || reserve<0 ||
            !speed.isFinite() || speed<=0f || speed>8f || thermal<0 || memoryPressure==null ||
            missing !in 0..10 || programme<0 || workers<0 || missing>0 && measuredMs==0L)
            return Result(mask,-1,-1)
        val consumed=ceil((measuredMs+ArchiveCameraChange.QUEUE_LEAD_MS)*speed.toDouble()).toLong()
        val fits=unread && thermal<=2 && !memoryPressure &&
            (missing==0 || workers>0 && programme==0) && measuredMs<availableMs &&
            reserve-consumed>=app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
        return Result(mask,consumed,if (fits) 1 else 0)
    }
}
