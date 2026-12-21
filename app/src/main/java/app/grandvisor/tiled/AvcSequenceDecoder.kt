package app.grandvisor.tiled

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Looper
import android.os.SystemClock
import app.grandvisor.PlanA31OwnerTrace
import java.nio.ByteBuffer

/** Worker-confined, single codec output for independently admitted clear AVC groups.
 * Decoder timestamps are output tokens. Only raceUs may drive the playback clock. */
internal object AvcSequenceDecoder {
    data class Output(val raceUs: Long, val camera: Int, val width: Int, val height: Int)
    private data class Packet(val token: Long, val output: Output, val data: ByteBuffer, val firstInGroup: Boolean)

    class PrimedInput internal constructor(
        internal val start: Long, internal val wire: ByteBuffer
    ) : AutoCloseable {
        private val memory = app.grandvisor.MediaMemoryAccounting.process
        private val kind = app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT
        init { memory.record(this, kind, wire.capacity().toLong()) }
        override fun close() { memory.record(this, kind, 0L) }
    }

    /** Pack the first actual GOP before the existing video decoder is retired.
     * The playback worker consumes this result and reuses its scratch allocation. */
    fun prime(input: List<AvcArchiveSamples.Lane>, laneCapacity: Int, maxWidth: Int,
              maxHeight: Int, budget: Long, active: () -> Boolean): PrimedInput {
        val scratch = ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(laneCapacity))
        val (start, wire) = AvcArchiveSamples.read(input, active, scratch)
        val written = NativeAvcSequence.packDirect(wire, wire.remaining(), 0L, start, budget)
        require(written in 1..wire.capacity())
        wire.limit(written)
        val packets = unpack(wire.duplicate(), 0L, budget)
        require(packets.all { it.output.width in 1..maxWidth && it.output.height in 1..maxHeight })
        return PrimedInput(start, wire)
    }

    private fun unpack(input: ByteBuffer, base: Long, budget: Long): List<Packet> {
        require(input.long in 1..budget)
        val count = input.int
        require(count in 2..800)
        val packets = List(count) { index ->
            val token = input.long
            require(token in base until base + count)
            val output = Output(input.long, input.int, input.int, input.int)
            val length = input.int
            require(length in 1..input.remaining())
            val data = input.slice().apply { limit(length) }
            input.position(input.position() + length)
            Packet(token, output, data, index == 0)
        }
        require(!input.hasRemaining() && packets.distinctBy { it.token }.size == count)
        return packets
    }

    /** An epoch owns exactly one decoder, including changes of resolution.
     * The sink gets complete views after the last codec slot has been returned. */
    fun play(groups: Sequence<List<AvcArchiveSamples.Lane>>, maxWidth: Int, maxHeight: Int,
             budget: Long, active: () -> Boolean,
             clock: AvcProgrammeClock? = null, decoderName: String? = null, late: (Long) -> Unit = {},
             owners: AvcCodecOwners = AvcCodecOwners(), codecRate: Int? = null,
             lanes: Int = 8, primed: PrimedInput? = null, onCodecGeneration: (Long) -> Unit = {},
             present: (Long, List<AvcFrameQueue.Frame>) -> Unit) {
        val queue = AvcFrameQueue.mapped(budget, app.grandvisor.MediaMemoryAccounting.process)
        try {
            if (clock == null) {
                decodeRows(groups, maxWidth, maxHeight, budget, active, decoderName, null, queue,
                    owners, codecRate, lanes, primed, onCodecGeneration, present)
                return
            }
            val pipe = AvcPresentationPipe<ReadyRow>(active)
            pipe.run({
                decodeRows(groups, maxWidth, maxHeight, budget, pipe::running, decoderName, pipe, queue,
                    owners, codecRate, lanes, primed, onCodecGeneration, present)
            }) { row ->
                if (clock.awaitFrame(row.time, row.period, active)) present(row.time, row.frames)
                else late(row.time)
            }
        } finally { queue.close() }
    }

    private class ReadyRow(val time: Long, val period: Long, val frames: List<AvcFrameQueue.Frame>)

    private fun decodeRows(groups: Sequence<List<AvcArchiveSamples.Lane>>, maxWidth: Int, maxHeight: Int,
                           budget: Long, active: () -> Boolean, decoderName: String?,
                           pipe: AvcPresentationPipe<ReadyRow>?, queue: AvcFrameQueue, owners: AvcCodecOwners,
                           codecRate: Int?, lanes: Int, primed: PrimedInput?,
                           onCodecGeneration: (Long) -> Unit,
                           present: (Long, List<AvcFrameQueue.Frame>) -> Unit) {
        var period = 0L
        var maximumRows = 1
        val largestImage = maxWidth.toLong() * maxHeight * 3 / 2
        val scratch = primed?.wire ?: ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(lanes))
        val charge = Any()
        val memory = app.grandvisor.MediaMemoryAccounting.process
        val kind = app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT
        if (primed == null) memory.record(charge, kind, scratch.capacity().toLong())
        try {
            decodeBuffers(groups.map { AvcArchiveSamples.read(it, active, scratch) }, maxWidth, maxHeight, budget, active,
                { stamps ->
                    val start = stamps.first().raceUs
                    val step = stamps.minOf { if (it.raceUs > start) it.raceUs - start else Long.MAX_VALUE }
                    check(step != Long.MAX_VALUE && (period == 0L || period == step))
                    period = step
                    maximumRows = stamps.count { it.camera == stamps.first().camera }
                    queue.register(stamps)
                }, { eos ->
                    queue.drain(active, transfer = pipe != null) { time, frames ->
                        if (pipe == null) present(time, frames)
                        else pipe.submit(ReadyRow(time, period, frames))
                    }
                    pipe?.reclaim(if (eos) 1 else maximumRows, { queue.needsSpace(largestImage) }) { queue.recycle(it.frames) }
                }, decoderName, owners, codecRate, primed, recordNativeOwnership = pipe != null,
                onCodecGeneration = onCodecGeneration) { stamp, image ->
                queue.receive(stamp) { AvcFrameQueue.copyImage(image, it) }
            }
            check(queue.empty)
        } finally { if (primed == null) memory.record(charge, kind, 0L) }
    }

    /** Sink consumes each image before returning. Never keep an Android codec slot
     * while waiting for a different camera or for its presentation deadline. */
    fun decode(groups: Sequence<Pair<Long, ByteArray>>, maxWidth: Int, maxHeight: Int,
               budget: Long, active: () -> Boolean,
               register: (List<Output>) -> Unit = {}, afterRelease: (Boolean) -> Unit = {},
               decoderName: String? = null, owners: AvcCodecOwners = AvcCodecOwners(), consume: (Output, Image) -> Unit) {
        val scratch = ByteBuffer.allocateDirect(AvcArchiveSamples.STAGING_BYTES)
        decodeBuffers(groups.map { (start, data) ->
            scratch.clear()
            scratch.put(data)
            scratch.flip()
            start to scratch
        }, maxWidth, maxHeight, budget, active, register, afterRelease, decoderName, owners, null, consume = consume)
    }

    private fun decodeBuffers(groups: Sequence<Pair<Long, ByteBuffer>>, maxWidth: Int, maxHeight: Int,
               budget: Long, active: () -> Boolean, register: (List<Output>) -> Unit,
               afterRelease: (Boolean) -> Unit, decoderName: String?, owners: AvcCodecOwners, codecRate: Int?,
               primed: PrimedInput? = null,
               recordNativeOwnership: Boolean = false,
               onCodecGeneration: (Long) -> Unit = {},
               consume: (Output, Image) -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(maxWidth in 1..1920 && maxHeight in 1..1080 && budget > 0)
        var nextToken = 0L
        var expectedStart: Long? = null
        val pending = HashMap<Long, Output>()
        val input = sequence {
            if (primed != null) yield(primed.start to primed.wire)
            yieldAll(groups)
        }
        val packets = input.flatMap { (start, wire) ->
            check(active() && (expectedStart == null || start == expectedStart))
            check(wire.position() == 0 && wire.isDirect && !wire.isReadOnly)
            if (primed == null || nextToken != 0L) {
                val written = NativeAvcSequence.packDirect(wire, wire.remaining(), nextToken, start, budget)
                require(written in 1..wire.capacity())
                wire.limit(written)
            }
            val group = unpack(wire, nextToken, budget)
            require(group.all { it.output.width in 1..maxWidth && it.output.height in 1..maxHeight })
            val stamps = group.map { it.output }
            var hasStart = false
            var next = Long.MAX_VALUE
            var last = start
            for (stamp in stamps) {
                val time = stamp.raceUs
                require(time >= start)
                if (time == start) hasStart = true else next = minOf(next, time)
                last = maxOf(last, time)
            }
            require(hasStart && next != Long.MAX_VALUE)
            expectedStart = Math.addExact(last, next - start)
            register(stamps)
            nextToken += group.size
            group.asSequence()
        }.iterator()
        require(packets.hasNext())
        var packet: Packet? = packets.next()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
            packet!!.output.width, packet.output.height).apply {
            codecRate?.let { setFloat(MediaFormat.KEY_OPERATING_RATE, it.toFloat()) }
            setInteger(MediaFormat.KEY_MAX_WIDTH, maxWidth)
            setInteger(MediaFormat.KEY_MAX_HEIGHT, maxHeight)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        }
        val codec = decoderName?.let { MediaCodec.createByCodecName(it) }
            ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val generation = owners.created()
        val ownership = if (recordNativeOwnership) PlanA31OwnerTrace.Owner() else null
        val slots = AvcCodecOwners.Slots()
        var completed = false
        try {
            onCodecGeneration(generation)
            check(active())
            codec.configure(format, null, null, 0)
            check(active())
            codec.start()
            owners.started(generation)
            val info = MediaCodec.BufferInfo()
            var eos = false
            var progress = SystemClock.elapsedRealtime()
            while (true) {
                check(active() && SystemClock.elapsedRealtime() - progress < 10_000L)
                var queued = false
                if (!eos) {
                    // Never borrow an input slot while a playlist or fragment
                    // read can block the packet iterator.
                    if (packet == null && packets.hasNext()) packet = packets.next()
                    val slot = codec.dequeueInputBuffer(2_000)
                    if (slot >= 0) {
                        slots.inputAcquired++
                        check(active())
                        queued = true
                        val p = packet
                        if (p == null) {
                            codec.queueInputBuffer(slot, 0, 0, nextToken, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eos = true
                        } else {
                            val buffer = requireNotNull(codec.getInputBuffer(slot))
                            buffer.clear()
                            buffer.put(p.data)
                            check(!pending.containsKey(p.token))
                            codec.queueInputBuffer(slot, 0, buffer.position(), p.token, 0)
                            pending[p.token] = p.output
                            if (p.firstInGroup) ownership?.decision("archive.avc.stitch", generation, p.token,
                                invoked = true, accepted = true, consumed = true, reference = false, route = "AVC_VIDEO_QUEUE")
                            packet = null
                        }
                        slots.inputQueued++
                    }
                }
                val slot = codec.dequeueOutputBuffer(info, if (queued) 0L else 2_000L)
                if (slot < 0) continue
                slots.outputAcquired++
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val owner = pending.remove(info.presentationTimeUs) ?: run {
                            slots.unmatchedOutput++
                            error("AVC output token has no input owner")
                        }
                        requireNotNull(codec.getOutputImage(slot)).use { image ->
                            check(active() && image.cropRect.width() == owner.width &&
                                image.cropRect.height() == owner.height)
                            consume(owner, image)
                            ownership?.render("archive.avc.planes", generation, info.presentationTimeUs, route = "AVC_I420_POOL")
                        }
                        progress = SystemClock.elapsedRealtime()
                    }
                } finally {
                    codec.releaseOutputBuffer(slot, false)
                    slots.outputReturned++
                }
                // Paused audio can hold presentation indefinitely. The watchdog
                // measures time denied decoder progress, excluding the sink.
                val sinkStart = SystemClock.elapsedRealtime()
                afterRelease(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                progress += SystemClock.elapsedRealtime() - sinkStart
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            check(eos && pending.isEmpty() && slots.inputAcquired == slots.inputQueued &&
                slots.outputAcquired == slots.outputReturned)
            completed = true
        } finally {
            var released = false
            try {
                codec.release()
                released = true
            } finally { owners.finish(generation, completed, released, slots) }
        }
    }
}
