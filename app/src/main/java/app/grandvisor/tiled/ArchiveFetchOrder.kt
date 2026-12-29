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
