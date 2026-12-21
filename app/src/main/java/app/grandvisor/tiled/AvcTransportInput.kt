package app.grandvisor.tiled

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.container.NalUnitUtil

/** Clear, independently decodable HLS transport segments on the programme clock. */
internal object AvcTransportInput {
    private const val TS_PACKET_BYTES = 188

    internal fun validatePackets(bytes: ByteArray, active: () -> Boolean) {
        require(bytes.size >= TS_PACKET_BYTES * 3 && bytes.size % TS_PACKET_BYTES == 0) {
            "Expected complete MPEG-TS packets"
        }
        for (at in bytes.indices step TS_PACKET_BYTES) {
            if (at % (TS_PACKET_BYTES * 256) == 0) check(active())
            val header = bytes[at + 3].toInt()
            require(bytes[at] == 0x47.toByte() && bytes[at + 1].toInt() and 0x80 == 0 &&
                header and 0xc0 == 0 && header and 0x30 != 0) {
                "MPEG-TS packet has invalid framing, a transport error or scrambling"
            }
        }
    }

    class Opened(val source: MediaExtractor, val track: Int, val plan: AvcFragmentTiming.Plan)

    class Unsupported : IllegalArgumentException("Legacy AVC transport sample proof failed")

    fun open(bytes: ByteArray, durationUs: Long, active: () -> Boolean): Opened {
        try {
            return openValidated(bytes, durationUs, active)
        } catch (_: IllegalArgumentException) {
            throw Unsupported()
        } catch (_: java.io.IOException) {
            throw Unsupported()
        }
    }

    private fun openValidated(bytes: ByteArray, durationUs: Long, active: () -> Boolean): Opened {
        validatePackets(bytes, active)
        val source = MediaExtractor()
        var handedOff = false
        try {
            val track = selectVideo(source, bytes)
            val probe = MediaExtractor()
            val plan = try {
                val probeTrack = selectVideo(probe, bytes)
                val samples = ArrayList<AvcFragmentTiming.TransportSample>()
                val maxSamples = durationUs / 20_000L
                check(maxSamples in 2..100_000)
                while (probe.sampleTrackIndex != -1) {
                    check(active() && probe.sampleTrackIndex == probeTrack && samples.size < maxSamples)
                    val flags = probe.sampleFlags
                    require(flags == 0 || flags == MediaExtractor.SAMPLE_FLAG_SYNC)
                    samples += AvcFragmentTiming.TransportSample(probe.sampleTime, probe.sampleSize,
                        flags == MediaExtractor.SAMPLE_FLAG_SYNC)
                    probe.advance()
                }
                // Use the extractor's segment-relative clock exactly. Sliding
                // each lane to the same first frame would hide start offsets.
                val table = AvcFragmentTiming.transportTable(durationUs, samples)
                require(source.sampleSize == samples.first().size)
                AvcFragmentTiming.readReceipt(requireNotNull(NativeAvcSequence.planFragment(table)))
            } finally {
                probe.release()
            }
            handedOff = true
            return Opened(source, track, plan)
        } finally {
            if (!handedOff) source.release()
        }
    }

    private fun selectVideo(source: MediaExtractor, bytes: ByteArray): Int {
        source.setDataSource(object : MediaDataSource() {
            override fun getSize() = bytes.size.toLong()
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position !in 0L until bytes.size.toLong()) return -1
                val start = position.toInt()
                val count = minOf(size, bytes.size - start)
                bytes.copyInto(buffer, offset, start, start + count)
                return count
            }
            override fun close() = Unit
        })
        require(source.drmInitData == null)
        val videos = (0 until source.trackCount).filter {
            source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        val track = requireNotNull(videos.singleOrNull())
        val format = source.getTrackFormat(track)
        require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC)
        requireSdrColor(format)
        source.selectTrack(track)
        require(source.sampleTrackIndex == track && source.sampleTime == 0L &&
            source.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC)
        return track
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun requireSdrColor(format: MediaFormat) {
        // Some TS extractors publish dimensions and CSD without colour keys.
        // Read the original stream signalling before choosing the compositor's
        // existing limited-range BT.709 conversion.
        val csd = requireNotNull(format.getByteBuffer("csd-0")).duplicate()
        require(csd.remaining() in 5..4100)
        val bytes = ByteArray(csd.remaining()).also(csd::get)
        require(bytes[0] == 0.toByte() && bytes[1] == 0.toByte())
        val start = if (bytes[2] == 1.toByte()) 3 else {
            require(bytes[2] == 0.toByte() && bytes[3] == 1.toByte())
            4
        }
        require(bytes[start].toInt() and 31 == 7)
        val sps = NalUnitUtil.parseSpsNalUnit(bytes, start, bytes.size)
        require(sps.colorSpace == C.COLOR_SPACE_BT709 && sps.colorRange == C.COLOR_RANGE_LIMITED &&
            sps.colorTransfer == C.COLOR_TRANSFER_SDR)
    }
}
