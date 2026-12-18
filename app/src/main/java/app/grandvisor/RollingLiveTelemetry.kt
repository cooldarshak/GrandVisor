package app.grandvisor

/** Independent speed and gear histories, sharing immutable Rust blocks with
 * published prefixes. No full growing primitive array or native re-pack on
 * a normal publish. Native rejection is explicit and the builder falls back
 * to the previous append-only JVM model once. */
internal class RollingLiveTelemetry {
    private class Channel(private val bits:Int){
        data class Block(val time:TimingTimestamps,val values:TimingTelemetry)
        private val blocks=ArrayList<Block>()
        private var times=LongArray(BLOCK)
        private var values=ShortArray(BLOCK)
        private var used=0
        private var tail:Block?=null
        private var published:Block?=null
        val size get()=blocks.size*BLOCK+used
        private fun direct():Block?{
            if(used==0)return null
            tail?.takeIf{it.time.size==used}?.let{return it}
            val time=TimingTimestamps.packedBlock(times,used)?:return null
            val telemetry=TimingTelemetry.packedBlock(values,used,bits)?:return null
            return Block(time,telemetry).also{tail=it}
        }
        fun append(time:Long,value:Int?):Boolean{
            if(value==null||size>0&&time<=timeAt(size-1))return true
            if(used==BLOCK){
                blocks.add(direct()?:return false)
                times=LongArray(BLOCK);values=ShortArray(BLOCK);used=0;tail=null
            }
            times[used]=time;values[used]=value.toShort();used++;published=null
            return true
        }
        fun timeAt(i:Int):Long{
            val block=i/BLOCK;val local=i%BLOCK
            return if(block<blocks.size)blocks[block].time[local] else times[local]
        }
        fun valueAt(i:Int):Short{
            val block=i/BLOCK;val local=i%BLOCK
            return if(block<blocks.size)blocks[block].values[local].toShort() else values[local]
        }
        fun snapshot():Block?{
            published?.let{return it}
            if(size==0)return Block(TimingTimestamps.jvm(LongArray(0),0),TimingTelemetry.jvm(ShortArray(0),0))
            val all=if(used>0)blocks+listOf(direct()?:return null)else blocks.toList()
            if(all.size==1)return all.single().also{published=it}
            if(all.size>1024)return null
            val owners=Array(all.size){checkNotNull(all[it].time.native)}
            val lengths=IntArray(all.size){all[it].time.size}
            val time=TimingTimestamps.packedWindow(owners,IntArray(all.size),lengths,size)?:return null
            return Block(time,TimingTelemetry.shareNativeBlocks(all.map{it.values})).also{published=it}
        }
        fun copyTo(t:LongArray,v:ShortArray){
            require(t.size>=size&&v.size>=size)
            for(i in 0 until size){t[i]=timeAt(i);v[i]=valueAt(i)}
        }
    }
    private val speed=Channel(9)
    private val gear=Channel(4)
    private var published:SpeedLog?=null
    val speedCount get()=speed.size
    val gearCount get()=gear.size
    fun append(time:Long,kmh:Int?,g:Int?):Boolean{
        val beforeSpeed=speed.size;val beforeGear=gear.size
        val ok=speed.append(time,kmh)&&gear.append(time,g)
        if(speed.size!=beforeSpeed||gear.size!=beforeGear)published=null
        return ok
    }
    fun snapshot():SpeedLog?{
        published?.let{return it}
        val s=speed.snapshot()?:return null
        val g=gear.snapshot()?:return null
        return SpeedLog(s.time,s.values,speedCount,g.values,g.time,gearCount).also{published=it}
    }
    fun copyTo(t:LongArray,v:ShortArray,gt:LongArray,gv:ShortArray){
        speed.copyTo(t,v);gear.copyTo(gt,gv)
    }
    private companion object{const val BLOCK=2048}
}
