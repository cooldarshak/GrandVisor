package app.grandvisor.tiled

import java.nio.ByteBuffer

/** A virtual CMAF fragment. Keep only the new moof, never another copy of the video. */
internal class ArchiveGop private constructor(
    val startUs: Long, val endUs: Long, val last: Boolean,
    private val header: ByteArray, private val payload: Int, private val bytes: Int,
) {
    val size get() = header.size + bytes

    fun read(body: ArchiveFragmentLease, target: ByteArray, offset: Int, position: Int, count: Int) {
        require(position >= 0 && count in 0..size - position)
        val prefix = (header.size - position).coerceIn(0, count)
        if (prefix > 0) header.copyInto(target, offset, position, position + prefix)
        if (count > prefix) body.readInto(target, offset + prefix, payload + (position + prefix - header.size), count - prefix)
    }

    companion object {
        // Accept only our clear, single-trun writer. Reject open GOPs, composition
        // overlap, mixed random access and imprecise clocks before advertising cuts.
        fun inspect(size: Int, scale: Long, start: Long, duration: Long, nal: Int,
                    read: (Int, Int) -> ByteArray): List<ArchiveGop> {
            if (size < 116 || scale !in 1..1_000_000_000L || nal !in 1..4 ||
                duration !in 1..60_000_000L || start !in 0..Long.MAX_VALUE-duration) return emptyList()
            val head = ByteBuffer.wrap(read(0,92))
            val n = head.getInt(84)
            if (n !in 2..2048 || head.getInt(0) != 92+16*n || head.getInt(4) != 0x6d6f6f66 ||
                head.getInt(24) != 68+16*n || head.getInt(28) != 0x74726166 ||
                head.getInt(36) != 0x74666864 || head.getInt(40) != 0x20002 ||
                head.getInt(56) != 0x74666474 || head.getInt(60) != 0x1000000 ||
                head.getInt(72) != 20+16*n || head.getInt(76) != 0x7472756e ||
                head.getInt(80) != 0x1000f01 || head.getInt(88) != 100+16*n || size <= 100+16*n) return emptyList()
            val base = head.getLong(64)
            val table = ByteBuffer.wrap(read(92,16*n+8))
            if (base < 0 || base > Long.MAX_VALUE-60*scale ||
                table.getInt(16*n) != size-(92+16*n) || table.getInt(16*n+4) != 0x6d646174) return emptyList()
            var pos = 100+16*n
            var ticks = 0L
            val cuts = mutableListOf<Int>()
            val offsets = mutableListOf<Int>()
            val times = mutableListOf<Long>()
            var minPts = Long.MAX_VALUE
            var maxPts = Long.MIN_VALUE
            for (i in 0 until n) {
                val step = table.int
                val length = table.int
                val sync = table.int and 0x10000 == 0
                val pts = ticks + table.int
                if (step <= 0 || length !in (nal+2)..(size-pos) || i == 0 && !sync) return emptyList()
                if (sync) {
                    if (i > 0 && (minPts != times.last() || maxPts != ticks)) return emptyList()
                    if (pts != ticks || ticks*1_000_000 % scale != 0L) return emptyList()
                    var cursor = pos
                    while (cursor < pos+length) {
                        if (pos+length-cursor < nal+2) return emptyList()
                        val prefix = read(cursor,nal+2)
                        var len = 0
                        repeat(nal) { len = (len shl 8) or (prefix[it].toInt() and 255) }
                        if (len !in 2..(pos+length-cursor-nal) ||
                            (prefix[nal].toInt() ushr 1 and 63) !in 19..20) return emptyList()
                        cursor += nal+len
                    }
                    cuts += i
                    times += ticks
                    offsets += pos
                    minPts = pts
                    maxPts = pts
                }
                minPts = minOf(minPts,pts)
                maxPts = maxOf(maxPts,pts+step)
                ticks += step
                if (ticks > 60*scale) return emptyList()
                pos += length
            }
            if (pos != size || cuts.size < 2 || minPts != times.last() || maxPts != ticks ||
                ticks*1_000_000 != duration*scale) return emptyList()
            cuts += n
            offsets += size
            times += ticks
            return (0 until cuts.lastIndex).map { i ->
                val count = cuts[i+1]-cuts[i]
                val bytes = offsets[i+1]-offsets[i]
                val h = ByteBuffer.allocate(100+16*count)
                h.put(head.array()).put(table.array(),16*cuts[i],16*count).putInt(bytes+8).putInt(0x6d646174)
                h.putInt(0,h.capacity()-8).putInt(24,h.capacity()-32).putLong(64,base+times[i])
                h.putInt(72,20+16*count).putInt(84,count).putInt(88,h.capacity())
                ArchiveGop(start+times[i]*1_000_000/scale,start+times[i+1]*1_000_000/scale,
                    i == cuts.lastIndex-1,h.array(),offsets[i],bytes)
            }
        }
    }
}

/** A camera switch can enter midway through a parent. That suffix alone
 * must never earn whole-fragment cache retirement or picker delivery credit. */
internal class ArchiveGopDelivery {
    private var identity = java.lang.ref.WeakReference<Any>(null)
    private var generation = -1L
    private var next = -1L

    fun complete(storage: Any, epoch: Long, first: Boolean, part: ArchiveGop): Boolean {
        if (first) {
            identity = java.lang.ref.WeakReference(storage)
            generation = epoch
        } else if (identity.get() !== storage || epoch != generation || next != part.startUs) {
            identity.clear()
            return false
        }
        next = part.endUs
        if (part.last) identity.clear()
        return part.last
    }
}
