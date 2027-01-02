package app.grandvisor.tiled

import java.nio.ByteBuffer

internal data class ArchivePhaseWindow(val startUs: Long, val endUs: Long, val frames: Int) {
    fun submittedPhase(lowerUs: Long, upperUs: Long, submittedUs: Long): Int? {
        val controller = phaseFor(lowerUs, upperUs) ?: return null
        return controller.takeIf { phaseFor(submittedUs, submittedUs) == it }
    }

    fun phaseFor(lowerUs: Long, upperUs: Long): Int? {
        val duration = endUs-startUs
        if (startUs < 0 || duration !in 1L..512_000_000L || frames !in 2..512 ||
            lowerUs < startUs || upperUs < lowerUs || upperUs >= endUs) return null
        val first = ((lowerUs-startUs)*frames/duration).toInt()
        val last = ((upperUs-startUs)*frames/duration).toInt()
        return first.takeIf { it == last }
    }
}

/** A virtual CMAF fragment. Keep only the new moof, never another copy of the video. */
internal class ArchiveGop private constructor(
    val startUs: Long, val endUs: Long, val last: Boolean,
    private val header: ByteArray, private val payload: Int, private val bytes: Int,
    private val trailer: ByteArray? = null,
) {
    val size get() = header.size + bytes + (trailer?.size ?: 0)

    fun read(body: ArchiveFragmentLease, target: ByteArray, offset: Int, position: Int, count: Int) {
        require(position >= 0 && count in 0..size - position)
        val prefix = (header.size - position).coerceIn(0, count)
        if (prefix > 0) header.copyInto(target, offset, position, position + prefix)
        val dataAt = position + prefix - header.size
        val dataCount = (bytes - dataAt).coerceIn(0, count - prefix)
        if (dataCount > 0) body.readInto(target, offset + prefix, payload + dataAt, dataCount)
        val remaining = count - prefix - dataCount
        if (remaining > 0) {
            val at = dataAt + dataCount - bytes
            requireNotNull(trailer).copyInto(target, offset + prefix + dataCount, at, at + remaining)
        }
    }

    data class Window(val startUs: Long, val durationUs: Long) {
        fun reject(reason: String): List<ArchiveGop> {
            if (app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder","CAMERA_SOURCE_CUT_REJECT startUs=$startUs reason=$reason")
            return emptyList()
        }
    }

    companion object {
        /** A provider fragment may have an styp/sidx, compact tfhd defaults and
         * non-VCL NALs. Use the already validated, contiguous sample ranges.
         * Build only a canonical header and table. The payload stays in its
         * original lease, at the provider's actual byte offsets. */
        fun fromSource(feed: HevcClearCmafGridComposer.ParsedFeed, window: Window, sequence: Int): List<ArchiveGop> {
            val source = feed.fragments.singleOrNull() ?: return emptyList()
            val samples = source.samples
            val count = samples.size
            val scale = feed.track.timescale ?: return emptyList()
            val track = feed.track.trackId ?: return emptyList()
            val nal = feed.config.nalLengthSize
            if (!feed.syncIdrsVerified || feed.track.encrypted || track !in 1..0xffffffffL ||
                count !in 2..2048 || nal !in 1..4 || scale !in 1..1_000_000_000L ||
                window.durationUs !in 1..60_000_000L || window.startUs !in 0..Long.MAX_VALUE-window.durationUs)
                return emptyList()
            val first = samples.first()
            val table = ByteBuffer.allocate(count * 16)
            var cursor = first.offset
            for (sample in samples) {
                if (sample.bytes !== first.bytes || sample.offset != cursor ||
                    sample.length !in (nal+2)..(first.bytes.size-cursor) ||
                    sample.duration !in 1..Int.MAX_VALUE.toLong() ||
                    sample.compositionOffset !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return emptyList()
                table.putInt(sample.duration.toInt()).putInt(sample.length).putInt(sample.flags.toInt())
                    .putInt(sample.compositionOffset.toInt())
                cursor += sample.length
            }
            // parseFragmentSamples already verified exact mdat coverage.
            // Consume only the validated top-level boxes at their exact offsets.
            var clockPending = source.trailingClock
            val payloadEnd=cursor
            while (cursor < first.bytes.size) {
                val clock = source.producerTime
                if (clockPending && clock != null && first.bytes.size - cursor >= clock.size &&
                    clock.indices.all { first.bytes[cursor + it] == clock[it] }) {
                    cursor += clock.size
                    clockPending = false
                    continue
                }
                if (first.bytes.size-cursor < 8) return window.reject("TRAILING_DATA")
                val box=ByteBuffer.wrap(first.bytes,cursor,8)
                val length=box.int
                val type = box.int
                if (length !in 8..(first.bytes.size-cursor) ||
                    (type != 0x66726565 && !(cursor == source.localIndexAt && type == 0x73696478) &&
                        !(cursor == source.typeAt && type == 0x73747970)))
                    return window.reject("TRAILING_BOX")
                cursor+=length
            }
            if (clockPending) return window.reject("TRAILING_CLOCK_MISSING")
            cursor=payloadEnd
            // Sizes, sample count, decode time and trun offset are patched per piece below.
            val head = ByteBuffer.allocate(92)
            head.putInt(4,0x6d6f6f66).putInt(8,16).putInt(12,0x6d666864).putInt(20,sequence)
            head.putInt(28,0x74726166).putInt(32,20).putInt(36,0x74666864).putInt(40,0x20002)
                .putInt(44,track.toInt()).putInt(48,1).putInt(52,20).putInt(56,0x74666474)
                .putInt(60,0x1000000).putLong(64,source.baseDecodeTime)
                .putInt(76,0x7472756e).putInt(80,0x1000f01)
            table.rewind()
            val pieces = split(count, head, table, first.offset, cursor, scale, window.startUs, window.durationUs, nal, null, window,
                source.producerTime, source.trailingClock, source.localIndexAt >= 0)
            if ((source.localIndexAt >= 0 || source.typeAt >= 0) && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_LOCAL_INDEX startUs=${window.startUs} pieces=${pieces.size} samples=$count styp=${source.typeAt>=0} sidx=${source.localIndexAt>=0}")
            return pieces
        }

        // Accept only our clear, single-trun writer. Reject open GOPs, composition
        // overlap, mixed random access and imprecise clocks before advertising cuts.
        fun inspect(size: Int, scale: Long, start: Long, duration: Long, nal: Int,
                    verifiedParent: (() -> Unit)? = null,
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
            val table = ByteBuffer.wrap(read(92,16*n+8))
            if (table.getInt(16*n) != size-(92+16*n) || table.getInt(16*n+4) != 0x6d646174) return emptyList()
            return split(n,head,table,100+16*n,size,scale,start,duration,nal,read,verifiedParent=verifiedParent)
        }

        // For a provider track, every sync sample already passed the full
        // access-unit inspector. For a stitched output check the emitted NALs.
        private fun split(n: Int, head: ByteBuffer, table: ByteBuffer, payloadStart: Int,
                          size: Int, scale: Long, start: Long, duration: Long, nal: Int,
                          read: ((Int, Int) -> ByteArray)?, window: Window? = null,
                          producerTime: ByteArray? = null, trailingClock: Boolean = false, rebuildIndex: Boolean = false,
                          verifiedParent: (() -> Unit)? = null): List<ArchiveGop> {
            val base = head.getLong(64)
            if (base < 0 || base > Long.MAX_VALUE-60*scale) return emptyList()
            var pos = payloadStart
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
                    if (i > 0 && (minPts != times.last() || maxPts != ticks)) return window?.reject("PTS_OVERLAP") ?: emptyList()
                    if (pts != ticks) return window?.reject("SYNC_PTS_OFFSET") ?: emptyList()
                    if (ticks*1_000_000 % scale != 0L) return window?.reject("INEXACT_CLOCK") ?: emptyList()
                    var cursor = pos
                    while (read != null && cursor < pos+length) {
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
            if (pos != size || cuts.isEmpty() || minPts != times.last() || maxPts != ticks ||
                ticks*1_000_000 != duration*scale) return window?.reject("END_OR_DURATION") ?: emptyList()
            if (rebuildIndex && ticks > 0xffffffffL) return window?.reject("INDEX_DURATION") ?: emptyList()
            // The entire closed parent can be a switch point even when
            // there is no second IDR. Never invent an interior continuation.
            verifiedParent?.invoke()
            if (cuts.size < 2) return window?.reject("END_OR_DURATION") ?: emptyList()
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
                // Index only this verified local moof + mdat. The provider
                // fragment and its external references remain byte-identical.
                val indexedHeader = if (rebuildIndex) ByteBuffer.allocate(52+h.capacity())
                        .putInt(52).putInt(0x73696478).putInt(0x01000000)
                        .putInt(head.getInt(44)).putInt(scale.toInt()).putLong(base+times[i])
                        .putLong(0).putInt(1).putInt(h.capacity()+bytes)
                        .putInt((times[i+1]-times[i]).toInt()).putInt(0x90000000.toInt())
                        .put(h.array()).array() else h.array()
                val prefix = if (i == 0 && producerTime != null && !trailingClock)
                    producerTime + indexedHeader else indexedHeader
                ArchiveGop(start+times[i]*1_000_000/scale,start+times[i+1]*1_000_000/scale,
                    i == cuts.lastIndex-1,
                    prefix,
                    offsets[i],bytes, if (trailingClock && i == cuts.lastIndex-1) producerTime else null)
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
