package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteBuffer

/** Worker-owned clear VOD input. Each cursor must be positioned at a sync
 * sample with only its video track selected. The caller owns the cursor.
 * The offset comes from the manifest clock, never from aligning first arrivals. */
internal object AvcArchiveSamples {
    interface SampleSource : AutoCloseable {
        val clear: Boolean
        val sampleTrackIndex: Int
        val sampleTime: Long
        val sampleSize: Long
        val sampleFlags: Int
        fun getTrackFormat(track: Int): MediaFormat
        fun readSampleData(buffer: ByteBuffer, offset: Int): Int
        fun advance(): Boolean
    }

    class ExtractorSamples(private val extractor: MediaExtractor) : SampleSource {
        override val clear get() = extractor.drmInitData == null
        override val sampleTrackIndex get() = extractor.sampleTrackIndex
        override val sampleTime get() = extractor.sampleTime
        override val sampleSize get() = extractor.sampleSize
        override val sampleFlags get() = extractor.sampleFlags
        override fun getTrackFormat(track: Int): MediaFormat = extractor.getTrackFormat(track)
        override fun readSampleData(buffer: ByteBuffer, offset: Int): Int = extractor.readSampleData(buffer, offset)
        override fun advance(): Boolean = extractor.advance()
        override fun close() = extractor.release()
    }

    data class Lane(val camera: Int, val source: SampleSource, val track: Int, val offsetUs: Long) {
        constructor(camera: Int, extractor: MediaExtractor, track: Int, offsetUs: Long) :
            this(camera, ExtractorSamples(extractor), track, offsetUs)

        fun hasLimitedBt709(format: MediaFormat): Boolean =
            format.getInteger(MediaFormat.KEY_COLOR_RANGE, -1) == MediaFormat.COLOR_RANGE_LIMITED &&
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD, -1) == MediaFormat.COLOR_STANDARD_BT709 &&
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, -1) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
    }
    // The Rust wire reader checks the same aggregate, including framing.
    private const val LANE_BYTES = 2 * 1024 * 1024
    internal fun inputBytes(lanes: Int): Int {
        require(lanes in 2..MAX_AVC_FEEDS)
        return minOf(MAX_INPUT_BYTES, maxOf(4, lanes) * LANE_BYTES)
    }

    // Keep the same aggregate compressed limit even for large grids.
    private const val MAX_INPUT_BYTES = 16 * 1024 * 1024
    // Each frame can add a packet header and 64 normalized NAL start codes.
    // Reuse only once every packet of the previous group has entered MediaCodec.
    private const val LANE_OVERHEAD = AvcCadence.MAX_GROUP * (32 + 64 * 4) + 2 * 4104
    const val QUEUE_HEADER_BYTES = 32 // GVQ1
    const val STAGING_BYTES = QUEUE_HEADER_BYTES + MAX_INPUT_BYTES + MAX_AVC_FEEDS * LANE_OVERHEAD
    fun stagingBytes(lanes: Int) = inputBytes(lanes) + QUEUE_HEADER_BYTES + lanes * LANE_OVERHEAD

    fun read(lanes: List<Lane>, active: () -> Boolean, wire: ByteBuffer,
             independentEndUs: Long? = null): Pair<Long, ByteBuffer> {
        val independent = independentEndUs != null
        val validLanes = if (independent) 1..1 else 2..MAX_AVC_FEEDS
        require(lanes.size in validLanes && lanes.distinctBy { it.camera }.size == lanes.size)
        require(wire.isDirect && !wire.isReadOnly)
        wire.clear()
        wire.limit(inputBytes(maxOf(2, lanes.size)))
        // MediaExtractor can change the buffer cursor. Keep one independent
        // view per group so that cursor cannot change the packet writer.
        val sampleBytes = wire.duplicate()
        fun field(bytes: ByteBuffer?) {
            val data = requireNotNull(bytes).duplicate()
            require(data.remaining() in 5..4100)
            wire.putInt(data.remaining()).put(data)
        }
        wire.putInt(if (independent) 0x47564150 else 0x47564153).putInt(lanes.size) // GVAP or GVAS
        if (independentEndUs != null) wire.putLong(independentEndUs)
        var race: Long? = null
        var next: Long? = null
        var finished = 0
        for ((camera, source, track, offset) in lanes) {
            check(active())
            val format = source.getTrackFormat(track)
            require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC)
            require(source.clear && source.sampleTrackIndex == track)
            val start = Math.addExact(source.sampleTime, offset)
            require(start >= 0 && (race == null || race == start))
            race = start
            wire.putInt(camera).putInt(format.getInteger(MediaFormat.KEY_WIDTH))
                .putInt(format.getInteger(MediaFormat.KEY_HEIGHT))
            field(format.getByteBuffer("csd-0"))
            field(format.getByteBuffer("csd-1"))
            val countOffset = wire.position()
            wire.putInt(0)
            var count = 0
            while (source.sampleTrackIndex != -1) {
                check(active())
                require(source.sampleTrackIndex == track)
                val flags = source.sampleFlags
                require(flags and MediaExtractor.SAMPLE_FLAG_SYNC.inv() == 0)
                val time = Math.addExact(source.sampleTime, offset)
                val sync = flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                if (count > 0 && sync) {
                    require(time > start && (next == null || next == time))
                    next = time
                    break
                }
                require(count < AvcCadence.MAX_GROUP && (count != 0 || sync))
                val size = source.sampleSize
                require(size in 1L..(wire.remaining() - 12).toLong())
                wire.putLong(time).putInt(size.toInt())
                sampleBytes.clear()
                require(source.readSampleData(sampleBytes, wire.position()).toLong() == size)
                wire.position(wire.position() + size.toInt())
                count++
                if (!source.advance()) {
                    finished++
                    break
                }
            }
            require(count >= 2)
            wire.putInt(countOffset, count)
        }
        require(finished == 0 || finished == lanes.size)
        if (independentEndUs != null) {
            require(independentEndUs > requireNotNull(race) && (next == null || next == independentEndUs))
        }
        wire.flip()
        return requireNotNull(race) to wire
    }
}
