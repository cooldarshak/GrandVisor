package app.grandvisor.tiled

/** Schedule long transfers first within the existing bounded worker pool.
 * Throughput samples are per source and never influence rendition selection,
 * timeout, decoder count or the output order. */
internal class ArchiveFetchOrder(private val count:Int){
    init{require(count>0)}
    private val rates=DoubleArray(count)
    @Synchronized fun observe(index:Int,bytes:Int,elapsedMs:Long){
        if(index !in 0 until count||bytes<=0||elapsedMs<=0||elapsedMs>60_000)return
        val sample=bytes.toDouble()/elapsedMs
        rates[index]=if(rates[index]>0)rates[index]*0.75+sample*0.25 else sample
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
