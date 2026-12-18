package app.grandvisor


/** One owned exact live trajectory. Sealed blocks are Rust-only; the mutable
 * tail is bounded. Immutable publications alias blocks and retain only their
 * span indices. If any native admission rejects, the caller reconstructs the
 * exact JVM history once and retires this owner, never a lossy sample. */
internal class RollingLivePositions {
    private val blocks = ArrayList<DriverTrack>()
    private var times = LongArray(BLOCK)
    private var xs = FloatArray(BLOCK)
    private var ys = FloatArray(BLOCK)
    private var used = 0
    private var cachedTail: DriverTrack? = null
    private var published: DriverTrack? = null
    private var combined: DriverTrack? = null
    private var combinedEarlier: RollingLivePositions? = null
    private var combinedPrefix = -1
    private var combinedCurrentCount = -1

    val size get() = blocks.size * BLOCK + used
    private fun directTail(): DriverTrack? {
        if (used == 0) return null
        cachedTail?.takeIf { it.n == used }?.let { return it }
        val t = TimingTimestamps.packedBlock(times, used) ?: return null
        val xy = TimingCoordinates.packedBlock(xs, ys, used) ?: return null
        return DriverTrack(t, xy, used).also { cachedTail = it }
    }
    fun append(time: Long,x: Float,y: Float): Boolean {
        if (used == BLOCK) {
            val sealed = directTail() ?: return false
            blocks.add(sealed)
            times = LongArray(BLOCK); xs = FloatArray(BLOCK); ys = FloatArray(BLOCK)
            used = 0
            cachedTail = null
        }
        times[used]=time; xs[used]=x; ys[used]=y
        used++
        published=null
        combined=null
        return true
    }
    fun timeAt(index:Int):Long {
        require(index in 0 until size)
        val block=index/BLOCK;val local=index%BLOCK
        return if(block<blocks.size)blocks[block].timeline[local] else times[local]
    }
    fun xAt(index:Int):Float {
        require(index in 0 until size)
        val block=index/BLOCK;val local=index%BLOCK
        return if(block<blocks.size)blocks[block].xAt(local) else xs[local]
    }
    fun yAt(index:Int):Float {
        require(index in 0 until size)
        val block=index/BLOCK;val local=index%BLOCK
        return if(block<blocks.size)blocks[block].yAt(local) else ys[local]
    }
    private data class Span(val block:DriverTrack,val first:Int,val count:Int)
    private fun spans(first:Int,end:Int):List<Span>? {
        require(first in 0..end&&end<=size)
        val result=ArrayList<Span>()
        var at=first
        while(at<end){
            val i=at/BLOCK;val local=at%BLOCK
            val block=if(i<blocks.size)blocks[i] else directTail()?:return null
            val count=minOf(block.n-local,end-at)
            result.add(Span(block,local,count));at+=count
        }
        return result
    }
    private fun publish(spans:List<Span>):DriverTrack? {
        if(spans.isEmpty())return DriverTrack(LongArray(0),FloatArray(0),FloatArray(0),0)
        if(spans.size==1&&spans[0].first==0&&spans[0].count==spans[0].block.n)return spans[0].block
        if(spans.size>1024)return null
        val starts=IntArray(spans.size){spans[it].first}
        val lengths=IntArray(spans.size){spans[it].count}
        val count=lengths.sum()
        val t=Array(spans.size){checkNotNull(spans[it].block.timeline.native)}
        val p=Array(spans.size){checkNotNull(spans[it].block.coordinates.native)}
        val timeline=TimingTimestamps.packedWindow(t,starts,lengths,count)?:return null
        val points=TimingCoordinates.packedWindow(p,starts,lengths,count)?:return null
        return DriverTrack(timeline,points,count)
    }
    fun snapshot():DriverTrack? {
        combined=null;combinedEarlier=null;combinedPrefix=-1;combinedCurrentCount=-1
        published?.let{return it}
        return publish(spans(0,size)?:return null)?.also{published=it}
    }
    fun snapshotWithPrefix(earlier:RollingLivePositions,prefix:Int):DriverTrack? {
        if(earlier===combinedEarlier&&prefix==combinedPrefix&&size==combinedCurrentCount)combined?.let{return it}
        val spans=(earlier.spans(0,prefix)?:return null)+(spans(0,size)?:return null)
        return publish(spans)?.also{
            combined=it;combinedEarlier=earlier;combinedPrefix=prefix;combinedCurrentCount=size
        }
    }
    fun copyTo(t:LongArray,x:FloatArray,y:FloatArray){
        require(t.size>=size&&x.size>=size&&y.size>=size)
        for(i in 0 until size){t[i]=timeAt(i);x[i]=xAt(i);y[i]=yAt(i)}
    }
    companion object { const val BLOCK=2048 }
}
