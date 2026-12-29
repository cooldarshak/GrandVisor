package app.grandvisor.tiled

/** Diagnostic only. Never pass a partial entity to a player. Accept one
 * self-contained CMAF run, explicit sizes and an unambiguous sync table. */
internal object CameraRangeIndex {
    data class Window(val offset:Long,val size:Int,val first:Int,val end:Int,val count:Int)
    data class Probe(val window:Window, val firstEnd:Int, val pairEnd:Int, val nextSync:Int?)
    fun window(data:ByteArray,total:Long,phaseUs:Long,durationUs:Long):Window? =
        probe(data,total,phaseUs,durationUs)?.window

    fun probe(data:ByteArray,total:Long,phaseUs:Long,durationUs:Long):Probe? {
        if (total !in data.size.toLong()..16_777_216L || phaseUs !in 0 until durationUs ||
            durationUs>60_000_000L) return null
        val b=java.nio.ByteBuffer.wrap(data)
        fun boxes(start:Int,end:Int,kind:Int):Int? {
            var i=start
            var found:Int?=null
            while (i<=end-8) {
                val size=b.getInt(i)
                if (size<8 || size>end-i) return null
                if (b.getInt(i+4)==kind) {
                    if (found!=null) return null
                    found=i
                }
                i+=size
            }
            return found.takeIf { i==end }
        }
        var moof=0
        while (moof<=data.size-8 && b.getInt(moof+4)!=0x6d6f6f66) {
            val size=b.getInt(moof)
            if (size !in 8..data.size-moof || b.getInt(moof+4) !in
                listOf(0x73747970,0x73696478,0x656d7367,0x70726674,0x66726565)) return null
            moof+=size
        }
        if (moof>data.size-8 || b.getInt(moof) !in 8..data.size-moof-8) return null
        val mdat=moof+b.getInt(moof)
        if (b.getInt(mdat+4)!=0x6d646174 || b.getInt(mdat)<8 || mdat.toLong()+b.getInt(mdat)>total) return null
        val traf=boxes(moof+8,mdat,0x74726166) ?: return null
        val end=traf+b.getInt(traf)
        val tfhd=boxes(traf+8,end,0x74666864) ?: return null
        val trun=boxes(traf+8,end,0x7472756e) ?: return null
        if (b.getInt(tfhd)<16 || b.getInt(trun)<20) return null
        val header=b.getInt(tfhd+8)
        if (header and 0x020000==0 || header and 0x02003a.inv()!=0) return null
        val defaults=tfhd+16+Integer.bitCount(header and 0x3a)*4
        if (defaults!=tfhd+b.getInt(tfhd)) return null
        val defaultFlags=if (header and 32!=0) b.getInt(defaults-4) else null
        val flags=b.getInt(trun+8)
        val n=b.getInt(trun+12)
        if (n !in 2..1024 || flags and 0x01000f05.inv()!=0 || flags and 0x201!=0x201 ||
            flags and 0x404==0x404 || b.getInt(trun+16)!=mdat+8-moof) return null
        val first=flags and 4!=0
        val step=4*Integer.bitCount(flags and 0xf00)
        var at=trun+20+(if (first) 4 else 0)
        if (at+n*step!=trun+b.getInt(trun)) return null
        val offsets=IntArray(n+1)
        val sync=mutableListOf<Int>()
        offsets[0]=mdat+8
        var duration=0
        var compositionOffset:Int?=null
        for (i in 0 until n) {
            if (flags and 256!=0) {
                val ticks=b.getInt(at)
                if (ticks<=0 || i!=0 && duration!=ticks) return null
                duration=ticks
                at+=4
            }
            val length=b.getInt(at)
            if (length !in 1..(mdat+b.getInt(mdat)-offsets[i])) return null
            offsets[i+1]=offsets[i]+length
            at+=4
            val sample=when {
                flags and 1024!=0 -> b.getInt(at).also { at+=4 }
                i==0 && first -> b.getInt(trun+20)
                else -> defaultFlags ?: return null
            }
            val depends=(sample ushr 24) and 3
            if (depends==3 || depends==1 && sample and 0x10000==0) return null
            if (sample and 0x10000==0) sync.add(i)
            if (flags and 2048!=0) {
                // This experiment maps a uniform presentation timeline. Do
                // not silently substitute decode order for reordered PTS.
                val delta=b.getInt(at)
                if (compositionOffset!=null && compositionOffset!=delta) return null
                compositionOffset=delta
                at+=4
            }
        }
        if (offsets[n]!=mdat+b.getInt(mdat) || sync.firstOrNull()!=0) return null
        val frame=(phaseUs*n/durationUs).toInt()
        val start=sync.lastOrNull { it<=frame } ?: return null
        val stop=sync.firstOrNull { it>=frame+2 } ?: n
        if (stop-frame<2 || offsets[stop]-offsets[start] !in 1..1_048_576) return null
        return Probe(Window(offsets[start].toLong(),offsets[stop]-offsets[start],start,stop,n),
            offsets[start+1],offsets[frame+2],stop.takeIf { it<n && it in sync })
    }
}
