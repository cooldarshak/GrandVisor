package app.grandvisor.tiled

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer

/** Worker-confined, single codec output for independently admitted clear AVC groups.
 * Decoder timestamps are output tokens. Only raceUs may drive the playback clock. */
internal object AvcSequenceDecoder {
    data class Output(val raceUs: Long, val camera: Int, val width: Int, val height: Int)
    private data class Packet(val token: Long, val output: Output, val data: ByteBuffer)

    private fun unpack(bytes: ByteArray, base: Long, budget: Long): List<Packet> {
        val input = ByteBuffer.wrap(bytes)
        require(input.long in 1..budget)
        val count = input.int
        require(count in 2..800)
        val packets = List(count) {
            val token = input.long
            require(token in base until base + count)
            val output = Output(input.long, input.int, input.int, input.int)
            val length = input.int
            require(length in 1..input.remaining())
            val data = input.slice().apply { limit(length) }
            input.position(input.position() + length)
            Packet(token, output, data)
        }
        require(!input.hasRemaining() && packets.distinctBy { it.token }.size == count)
        return packets
    }

    /** Sink consumes each image before returning. Never keep an Android codec slot
     * while waiting for a different camera or for its presentation deadline. */
    fun decode(groups: Sequence<Pair<Long, ByteArray>>, maxWidth: Int, maxHeight: Int,
               budget: Long, active: () -> Boolean, consume: (Output, Image) -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(maxWidth in 1..1920 && maxHeight in 1..1080 && budget > 0)
        var nextToken = 0L
        var previousEnd = -1L
        val pending = HashMap<Long, Output>()
        val packets = groups.flatMap { (start, wire) ->
            check(active() && start > previousEnd)
            val encoded = requireNotNull(NativeAvcSequence.pack(wire, nextToken, start, budget))
            val group = unpack(encoded, nextToken, budget)
            require(group.all { it.output.width in 1..maxWidth && it.output.height in 1..maxHeight })
            previousEnd = group.maxOf { it.output.raceUs }
            nextToken += group.size
            group.asSequence()
        }.iterator()
        require(packets.hasNext())
        var packet: Packet? = packets.next()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
            packet!!.output.width, packet.output.height).apply {
            setInteger(MediaFormat.KEY_MAX_WIDTH, maxWidth)
            setInteger(MediaFormat.KEY_MAX_HEIGHT, maxHeight)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var eos = false
            var progress = SystemClock.elapsedRealtime()
            while (true) {
                check(active() && SystemClock.elapsedRealtime() - progress < 10_000L)
                if (!eos) {
                    val slot = codec.dequeueInputBuffer(2_000)
                    if (slot >= 0) {
                        val p = packet
                        if (p == null) {
                            codec.queueInputBuffer(slot, 0, 0, nextToken, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eos = true
                        } else {
                            val buffer = requireNotNull(codec.getInputBuffer(slot))
                            buffer.clear()
                            buffer.put(p.data)
                            pending[p.token] = p.output
                            codec.queueInputBuffer(slot, 0, buffer.position(), p.token, 0)
                            packet = if (packets.hasNext()) packets.next() else null
                        }
                    }
                }
                val slot = codec.dequeueOutputBuffer(info, 2_000)
                if (slot < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val owner = requireNotNull(pending.remove(info.presentationTimeUs))
                        requireNotNull(codec.getOutputImage(slot)).use { image ->
                            check(active() && image.cropRect.width() == owner.width &&
                                image.cropRect.height() == owner.height)
                            consume(owner, image)
                        }
                        progress = SystemClock.elapsedRealtime()
                    }
                } finally {
                    codec.releaseOutputBuffer(slot, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            check(eos && pending.isEmpty())
        } finally {
            codec.release()
        }
    }
}
