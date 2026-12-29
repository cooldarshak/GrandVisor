package app.grandvisor

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import app.grandvisor.tiled.HevcArchiveVodSession
import app.grandvisor.tiled.HevcCatchUpProof
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque

object DiagnosticLogs { const val recording = false }

private const val BASE = 5_760_000L
private const val OFFSET = 1_000_000_000_000L
private const val STEP = 20_000L
private const val COUNT = 96
private const val FORMAT = -2
private fun tick(i: Int) = BASE + OFFSET + STEP * i

private fun readFixture(name: String): RecoveryPictures {
    DataInputStream(File("$name.bin").inputStream().buffered()).use { input ->
        fun block() = ByteArray(input.readInt()).also(input::readFully)
        val sets = List(3) { block() }
        val bytes = block()
        val words = IntArray(input.available() / 4) { input.readInt() }
        val proof = HevcCatchUpProof.decodePlan(bytes, 95, words)
        val samples = checkNotNull(proof.samples) { proof.reason }
        return checkNotNull(RecoveryPictures.build(BASE, proof.media, samples, sets))
    }
}

private data class Packet(val pts: Long, val flags: Int, val bytes: ByteArray)

// The delegate owns every pending index. A renderer release and a private
// discard cannot both claim it. Output is offered in PTS order within each IDR.
private class Codec(private val throttled: Boolean) : MediaCodecAdapter {
    private var delayedAt = -1
    var after = Int.MAX_VALUE
    var stalls = 0
    val input = ByteBuffer.allocate(256 * 1024)
    val packets = mutableListOf<Packet>()
    val available = ArrayDeque<Int>()
    val outstanding = mutableSetOf<Int>()
    val rendered = mutableListOf<Int>()

    val formats = ArrayDeque<MediaFormat>()
    private lateinit var activeFormat: MediaFormat
    override fun getOutputFormat() = activeFormat
    override fun getInputBuffer(index: Int) = input
    override fun dequeueInputBufferIndex(): Int {
        if (throttled && packets.size > after && packets.size % 3 == 0 && delayedAt != packets.size) {
            delayedAt = packets.size
            stalls++
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }
        return 0
    }

    override fun queueInputBuffer(index: Int, offset: Int, size: Int, ptsUs: Long, flags: Int) {
        packets += Packet(ptsUs, flags, input.array().copyOfRange(offset, offset + size))
    }

    override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int {
        if (throttled && outstanding.size >= 12) return MediaCodec.INFO_TRY_AGAIN_LATER
        val index = available.pollFirst() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        if (index == FORMAT) activeFormat = formats.removeFirst()
        if (index < 0) return index
        check(outstanding.add(index))
        val packet = packets[index]
        bufferInfo.set(0, packet.bytes.size, packet.pts, packet.flags)
        return index
    }

    override fun releaseOutputBuffer(index: Int, render: Boolean) {
        check(outstanding.remove(index)) { "Output $index released twice" }
        if (render) rendered += index
    }

    override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) =
        releaseOutputBuffer(index, true)

    override fun flush() {
        outstanding.clear()
        available.clear()
    }

    override fun release() = check(outstanding.isEmpty())
}

private enum class Delivery {
    EARLY, SPLIT, PARTIAL, LATE, TAIL, STALE, FLUSH, FORMAT, EOS, REJECT, RETRY, FORMAT_AFTER, RELEASE,
    OPEN, GAP, PAUSE, PAUSE_AFTER, REORDER, MISSING, DUPLICATE, ROUNDED,
    COLOR, CSD, CROP, WRONG_SIZE, SECURE, STATIC, HDR, DOUBLE
}

private class Fixture(val tiles: Int) {
    private val old = readFixture("old")
    private val replacement = readFixture("new")
    private val source = HevcArchiveVodSession(if (tiles == 2) 512 else 768, if (tiles == 9) 384 else 128)
    private fun format(width: Int) = MediaFormat(mutableMapOf(
        "mime" to "video/raw", "width" to width, "height" to source.codedHeight,
        "crop-left" to 0, "crop-top" to 0, "crop-right" to width - 1, "crop-bottom" to source.codedHeight - 1,
        "color-format" to 2130708361, "color-range" to 2, "color-standard" to 1, "color-transfer" to 3,
    ))
    private val plan = CatchUpRequest::class.java.getDeclaredField("plan").apply { isAccessible = true }

    // Save each distinct, byte-checked access unit once for the software
    // decoder. A trace consists of indices into this dictionary.
    init {
        check(old.order.contentEquals(replacement.order))
        DataOutputStream(File("units.bin").outputStream().buffered()).use { output ->
            for (data in listOf(old, replacement)) for (unit in data.units) {
                output.writeInt(unit.size)
                output.write(unit)
            }
        }
    }

    fun run(api: Int, rate: Int, n: Int, count: Int, delivery: Delivery): String {
        Build.VERSION.SDK_INT = api
        val codec = Codec(delivery == Delivery.RETRY)
        val window = ArchiveCameraReadAhead()
        val bridge = CatchUpCodecAdapter(codec, window, MediaCodecInfo.VideoCapabilities(rate.toDouble()),
            if (delivery == Delivery.STATIC) 0 else 4096, 2176)
        val start = n - count
        val info = MediaCodec.BufferInfo()

        val incumbent = format(if (tiles == 3) 512 else source.codedWidth)
        val replacementFormat = format(source.codedWidth)
        val rejected = setOf(Delivery.COLOR, Delivery.CSD, Delivery.CROP, Delivery.WRONG_SIZE,
            Delivery.SECURE, Delivery.STATIC, Delivery.HDR, Delivery.DOUBLE)
        with(replacementFormat.values) {
            when (delivery) {
                Delivery.COLOR -> put("color-standard", 6)
                Delivery.CSD -> put("csd-0", ByteBuffer.wrap(byteArrayOf(1)))
                Delivery.CROP -> put("crop-right", 63)
                Delivery.WRONG_SIZE -> put("width", 640)
                Delivery.SECURE -> put("feature-secure-playback", 1)
                Delivery.HDR -> put("hdr-static-info", ByteBuffer.wrap(byteArrayOf(2)))
                else -> Unit
            }
        }
        fun change(format: MediaFormat) {
            codec.formats.addLast(format)
            codec.available.addLast(FORMAT)
        }
        change(incumbent)
        check(bridge.dequeueOutputBufferIndex(info) == FORMAT && bridge.getOutputFormat() === incumbent)

        fun send(i: Int) {
            var index = bridge.dequeueInputBufferIndex()
            var attempts = 0
            while (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                check(delivery == Delivery.RETRY && attempts++ < COUNT)
                index = bridge.dequeueInputBufferIndex()
            }
            check(index >= 0)
            val bytes = old.units[i]
            codec.input.clear()
            codec.input.put(bytes)
            codec.input.flip()
            bridge.queueInputBuffer(index, 0, bytes.size, tick(old.order[i]), if (i == 0) 1 else 0)
        }

        repeat(n) { send(it) }
        var proposed = n
        val request = CatchUpRequest(source, 0, BASE + COUNT * STEP, RecoveryEdit.MANUAL) {
            proposed = ((it - BASE) / STEP).toInt()
            delivery != Delivery.REJECT
        }
        // This test isolates a prepared Rust proof from the network and session owner.
        plan.set(request, replacement)
        window.advancing = delivery != Delivery.PAUSE
        window.request = request
        window.offsetUs = OFFSET
        window.rendererUs = tick(start)
        val oldOutputs = (0 until n).sortedBy { codec.packets[it].pts }.drop(start)
        check(oldOutputs.firstOrNull()?.let { codec.packets[it].pts == tick(start) } == true)
        val delayed = if (delivery == Delivery.TAIL) 2 else 0
        codec.available.addAll(oldOutputs.dropLast(delayed))
        if (delivery == Delivery.GAP) codec.available.remove(oldOutputs[4])
        if (delivery == Delivery.FORMAT) change(replacementFormat)
        if (delivery == Delivery.EOS) {
            val i = oldOutputs.last()
            codec.packets[i] = codec.packets[i].copy(flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        val held = bridge.dequeueOutputBufferIndex(info)
        check(held >= 0 && info.presentationTimeUs == tick(start))
        codec.after = n
        send(n)
        val active = request.savedUs > 0
        // Declined first opportunity is a single data point, no later retries.
        if (!active) window.request = null
        for (i in n + 1 until COUNT) send(i)
        val prefix = "$api,$rate,$n,$count,$delivery"
        val mustDecline = delivery in setOf(Delivery.FORMAT, Delivery.EOS, Delivery.REJECT,
            Delivery.GAP, Delivery.PAUSE, Delivery.OPEN)
        if (mustDecline) check(!active) { "$prefix should retain the incumbent" }
        if (!active) {
            check(codec.packets.size == COUNT)
            for ((i, packet) in codec.packets.withIndex()) {
                check(packet.pts == tick(old.order[i]) && packet.bytes.contentEquals(old.units[i]))
            }
            bridge.releaseOutputBuffer(held, true)
            bridge.release()
            return "$prefix,declined,,,"
        }
        check(proposed in n - 6..n && proposed >= start + 8)
        check(replacement.closedPrefix(n))
        val ids = mutableListOf<Int>()
        for ((i, p) in codec.packets.withIndex()) {
            val t = ((p.pts - tick(0)) / STEP).toInt()
            val tag = (p.pts - tick(0)) % STEP
            val data = if (i < n) old else replacement
            val id = data.order.indexOf(t)
            check(id >= 0 && p.bytes.contentEquals(data.units[id]))
            ids += id + if (i < n) 0 else COUNT
            val expected = when {
                i < n || t >= n -> 0L
                t >= proposed -> 2L
                else -> 1L
            }
            check(tag == expected)
            check((p.flags and MediaCodec.BUFFER_FLAG_DECODE_ONLY != 0) == (api >= 34 && tag == 1L))
        }
        check(ids.distinct().size == ids.size)
        val newOutputs = (n until codec.packets.size)
            .filter { codec.packets[it].flags and MediaCodec.BUFFER_FLAG_DECODE_ONLY == 0 }
            .sortedBy { codec.packets[it].pts }
            .toMutableList()
        if (delivery == Delivery.REORDER || delivery == Delivery.MISSING) {
            val first = newOutputs.indexOfFirst { codec.packets[it].pts == tick(proposed) + 2L }
            check(first >= 0 && proposed <= n - 3)
            if (delivery == Delivery.REORDER) java.util.Collections.swap(newOutputs, first, first + 1)
            else newOutputs.removeAt(first + 1)
        }
        // Alter output metadata only. The bytes in the input dictionary
        // have already been checked against what the adapter submitted.
        if (delivery == Delivery.DUPLICATE || delivery == Delivery.ROUNDED) {
            val first = newOutputs.indexOfFirst { codec.packets[it].pts == tick(proposed) + 2L }
            check(first >= 0 && proposed < n - 1)
            val original = codec.packets[newOutputs[first]]
            if (delivery == Delivery.DUPLICATE) {
                codec.packets += original
                newOutputs.add(first + 1, codec.packets.lastIndex)
            } else {
                codec.packets += original.copy(pts = tick(proposed))
                newOutputs[first] = codec.packets.lastIndex
            }
        }
        codec.available.addAll(oldOutputs.takeLast(delayed))
        val split = when (delivery) {
            Delivery.LATE -> 0
            Delivery.SPLIT, Delivery.PARTIAL, Delivery.FLUSH, Delivery.FORMAT_AFTER, Delivery.RELEASE ->
                newOutputs.count { codec.packets[it].pts < tick(n - 1) }
            else -> newOutputs.size
        }
        val resizing = tiles == 3 || delivery in rejected
        val events = ArrayDeque<MediaFormat>()
        fun stage(format: MediaFormat) {
            events.addLast(format)
            change(format)
        }
        if (resizing) stage(replacementFormat)
        if (delivery == Delivery.DOUBLE) stage(format(source.codedWidth))
        codec.available.addAll(newOutputs.take(split))
        if (delivery == Delivery.FORMAT_AFTER) stage(format(source.codedWidth))
        if (delivery == Delivery.STALE) window.request = null
        if (delivery == Delivery.PAUSE_AFTER) window.advancing = false
        bridge.releaseOutputBuffer(held, true)
        var reveal = n
        val receipts = checkNotNull(window.visible).receipts
        for (t in start + 1 until COUNT) {
            window.rendererUs = tick(t)
            val resume = if (delivery == Delivery.PARTIAL) minOf(n, proposed + 1) else n
            if (t == resume) codec.available.addAll(newOutputs.drop(split))
            check(!receipts.renderable(tick(t) - OFFSET))
            check(receipts.codecTimeUs(tick(t) - OFFSET) == tick(t) - OFFSET)
            var index = bridge.dequeueOutputBufferIndex(info)
            var changed = false
            while (index == FORMAT) {
                check(bridge.getOutputFormat() === events.removeFirst()) { "$prefix wrong format event" }
                check(!receipts.renderable(tick(t) - OFFSET)) { "$prefix early receipt at format" }
                changed = true
                index = bridge.dequeueOutputBufferIndex(info)
            }
            check(index >= 0 && info.presentationTimeUs == tick(t)) {
                "$prefix proposed=$proposed expected=$t actual=${info.presentationTimeUs} index=$index"
            }
            val incoming = index >= n
            if (incoming) {
                check(events.isEmpty()) { "$prefix missing output format at tick $t" }
                reveal = minOf(t, reveal)
            } else {
                check(!changed && bridge.getOutputFormat() === incumbent) { "$prefix format before last old output" }
            }
            check(incoming == (t >= reveal)) { "$prefix old picture after replacement at $t" }
            check(receipts.renderable(tick(t) - OFFSET) == incoming) {
                "$prefix incorrect receipt at tick $t"
            }
            // A SurfaceTexture may report the tagged codec PTS rather than
            // the logical Media3 timestamp or scheduled release time.
            check(receipts.codecTimeUs(tick(t) - OFFSET) == codec.packets[index].pts - OFFSET)
            if (t % 2 == 0) bridge.releaseOutputBuffer(index, true)
            else bridge.releaseOutputBuffer(index, tick(t) * 1000)
            if (delivery == Delivery.RELEASE && t == start + 3) {
                bridge.release()
                check(window.visible == null && window.request == null)
                return "$prefix,released,,,"
            }
            if (delivery == Delivery.FLUSH && t == start + 3) {
                bridge.flush()
                check(window.visible == null && window.request == null)
                check(bridge.dequeueOutputBufferIndex(info) == MediaCodec.INFO_TRY_AGAIN_LATER)
                bridge.release()
                return "$prefix,flushed,,,"
            }
        }
        check(bridge.dequeueOutputBufferIndex(info) == MediaCodec.INFO_TRY_AGAIN_LATER)
        check(codec.available.isEmpty() && codec.outstanding.isEmpty())
        check(codec.rendered.size == count + COUNT - n)
        check(reveal in proposed..n)
        when (delivery) {
            Delivery.LATE, Delivery.SPLIT, Delivery.STALE, Delivery.FORMAT_AFTER,
            Delivery.PAUSE_AFTER, Delivery.MISSING, Delivery.REORDER,
            Delivery.DUPLICATE, Delivery.ROUNDED, in rejected -> check(reveal == n) { "$prefix unsafe replacement" }
            Delivery.PARTIAL -> check(reveal == minOf(n, proposed + 1))
            Delivery.EARLY, Delivery.TAIL -> check(reveal == proposed)
            Delivery.RETRY -> check(codec.stalls > 0)
            else -> error("Unexpected admission $prefix")
        }
        check(request.savedUs == (COUNT - reveal) * STEP)
        bridge.release()
        return "$prefix,decoded,$proposed,$reveal,${ids.joinToString(" ")}"
    }
}

fun main(args: Array<String>) {
    val fixture = Fixture(args.single().toInt())
    File("queue.csv").printWriter().use { out ->
        out.println("api,rate,sent,offered,delivery,outcome,proposed,reveal,units")
        for (api in listOf(33, 34)) {
            for (rate in listOf(90, 155, 260)) for (count in listOf(8, 10, 12, 14, 16)) {
                for (n in 16..88 step 3) for (delivery in listOf(
                    Delivery.EARLY, Delivery.LATE, Delivery.PARTIAL, Delivery.SPLIT, Delivery.TAIL
                )) out.println(fixture.run(api, rate, n, count, delivery))
            }
            for (delivery in listOf(Delivery.FLUSH, Delivery.STALE, Delivery.FORMAT,
                                    Delivery.EOS, Delivery.REJECT, Delivery.RETRY,
                                    Delivery.FORMAT_AFTER, Delivery.RELEASE, Delivery.GAP, Delivery.OPEN,
                                    Delivery.PAUSE, Delivery.PAUSE_AFTER, Delivery.REORDER, Delivery.MISSING,
                                    Delivery.DUPLICATE, Delivery.ROUNDED, Delivery.COLOR, Delivery.CSD,
                                    Delivery.CROP, Delivery.WRONG_SIZE, Delivery.SECURE, Delivery.STATIC,
                                    Delivery.HDR, Delivery.DOUBLE)) {
                val n = if (delivery == Delivery.OPEN) 26 else 25
                out.println(fixture.run(api, 260, n, if (delivery == Delivery.FORMAT) 10 else 12, delivery))
            }
        }
    }
}
