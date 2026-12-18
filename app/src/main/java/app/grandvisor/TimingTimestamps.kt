package app.grandvisor

import app.grandvisor.tiled.NativeHotPath

/** Immutable logical prefix. Completed native archives retain only the
 * compact Rust owner; live builders retain their append-only JVM prefix.
 * JVM reference reads use the same exact UTC values, without recreating arrays. */
internal class TimingTimestamps private constructor(
    val array: LongArray?,
    val native: NativeHotPath.CompactTimes?,
    val count: Int,
) {
    val handle: Long get() = native?.handle() ?: 0L
    operator fun get(index: Int): Long {
        require(index in 0 until count)
        return native?.at(index) ?: requireNotNull(array)[index]
    }
    val size: Int get() = count
    val indices: IntRange get() = 0 until count
    fun first(): Long = this[0]
    fun getOrNull(index: Int): Long? = if (index in indices) this[index] else null
    fun matches(values: LongArray, length: Int): Boolean {
        if (length != count || length > values.size) return false
        native?.let { return it.matches(values, length) }
        val stored = requireNotNull(array)
        if (stored === values) return true
        if (length == stored.size && length == values.size) return stored.contentEquals(values)
        for (i in 0 until length) if (stored[i] != values[i]) return false
        return true
    }
    fun floorIndex(utcMs: Long): Int {
        var low = 0; var high = count
        while (low < high) {
            val mid = (low + high) ushr 1
            if (this[mid] <= utcMs) low = mid + 1 else high = mid
        }
        return low - 1
    }
    fun copyOfRange(first: Int, end: Int): LongArray {
        require(first in 0..end && end <= count)
        return LongArray(end - first) { this[first + it] }
    }
    fun shiftedBy(offsetMs: Long): LongArray = LongArray(count) { this[it] + offsetMs }
    fun compact(pool: SpeedTimestampPool): TimingTimestamps =
        if (native != null) this else pool.freezeTimeline(requireNotNull(array), count)
    // Existing diagnostic/test access only. Production cache and sampler
    // consumers read indexed values or pass the compact native handle.
    fun legacyArray(): LongArray = array ?: LongArray(count) { this[it] }
    companion object {
        fun jvm(array: LongArray, count: Int): TimingTimestamps {
            require(count in 0..array.size)
            return TimingTimestamps(array, null, count)
        }
        fun packed(source: LongArray, count: Int): TimingTimestamps? =
            NativeHotPath.compactTimes(source, count)?.let { TimingTimestamps(null, it, count) }
        fun packedBlock(source: LongArray, count: Int): TimingTimestamps? =
            NativeHotPath.compactTimesBlock(source, count)?.let { TimingTimestamps(null, it, count) }
        fun packedWindow(owners: Array<NativeHotPath.CompactTimes>, starts: IntArray,
                         lengths: IntArray, count: Int): TimingTimestamps? =
            NativeHotPath.compactTimeWindow(owners, starts, lengths)?.let { TimingTimestamps(null, it, count) }
    }
}

/** Exact coordinates. Completed archives may use a single native packed owner;
 * live prefixes and any non-representable archive remain JVM float arrays. */
internal class TimingCoordinates private constructor(
    val xArray: FloatArray?,
    val yArray: FloatArray?,
    val native: NativeHotPath.CompactCoordinates?,
    val count: Int,
) {
    val handle: Long get() = native?.handle() ?: 0L
    fun xAt(index: Int): Float = native?.xAt(index) ?: requireNotNull(xArray)[index]
    fun yAt(index: Int): Float = native?.yAt(index) ?: requireNotNull(yArray)[index]
    fun legacyX(): FloatArray = xArray ?: FloatArray(count) { xAt(it) }
    fun legacyY(): FloatArray = yArray ?: FloatArray(count) { yAt(it) }
    companion object {
        fun jvm(x: FloatArray, y: FloatArray, count: Int): TimingCoordinates {
            require(count in 0..minOf(x.size, y.size))
            return TimingCoordinates(x, y, null, count)
        }
        fun packed(x: FloatArray, y: FloatArray, count: Int): TimingCoordinates? =
            NativeHotPath.compactCoordinates(x, y, count)?.let { TimingCoordinates(null, null, it, count) }
        fun packedBlock(x:FloatArray,y:FloatArray,count:Int):TimingCoordinates? =
            NativeHotPath.compactCoordinatesBlock(x,y,count)?.let { TimingCoordinates(null,null,it,count) }
        fun packedWindow(owners:Array<NativeHotPath.CompactCoordinates>,starts:IntArray,lengths:IntArray,count:Int):TimingCoordinates? =
            NativeHotPath.compactCoordinateWindow(owners,starts,lengths)?.let { TimingCoordinates(null,null,it,count) }
    }
}

/** Exact CarData values; keep live prefixes and unsupported archive inputs
 * in the original shorts, never keep both arrays and a native owner. */
internal class TimingTelemetry private constructor(
    val array: ShortArray?,
    val native: NativeHotPath.CompactTelemetry?,
    val count: Int,
    private val blocks:Array<TimingTelemetry>?=null,
    private val ends:IntArray?=null,
) {
    operator fun get(index: Int): Int {
        require(index in 0 until count)
        blocks?.let{parts->
            val limits=checkNotNull(ends)
            var low=0;var high=limits.size
            while(low<high){val mid=(low+high) ushr 1;if(limits[mid]<=index)low=mid+1 else high=mid}
            return parts[low][index-if(low==0)0 else limits[low-1]]
        }
        return native?.at(index) ?: requireNotNull(array)[index].toInt()
    }
    internal val nativeBacked:Boolean get()=native!=null||blocks!=null
    companion object {
        fun jvm(source: ShortArray, count: Int): TimingTelemetry {
            require(count in 0..source.size)
            return TimingTelemetry(source, null, count)
        }
        fun packed(source: ShortArray, count: Int, bits: Int): TimingTelemetry? =
            NativeHotPath.compactTelemetry(source, count, bits)?.let { TimingTelemetry(null, it, count) }
        fun packedBlock(source:ShortArray,count:Int,bits:Int):TimingTelemetry? =
            NativeHotPath.compactTelemetryBlock(source,count,bits)?.let{TimingTelemetry(null,it,count)}
        fun shareNativeBlocks(blocks:List<TimingTelemetry>):TimingTelemetry {
            if(blocks.isEmpty())return jvm(ShortArray(0),0)
            if(blocks.size==1)return blocks.single()
            check(blocks.all{it.native!=null})
            var count=0
            val ends=IntArray(blocks.size){i->Math.addExact(count,blocks[i].count).also{count=it}}
            return TimingTelemetry(null,null,count,blocks.toTypedArray(),ends)
        }
    }
}
