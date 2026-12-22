package app.grandvisor.tiled

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.container.NalUnitUtil
import app.grandvisor.MediaMemoryAccounting
import java.nio.ByteBuffer

/** Clear, independently decodable HLS transport segments on the programme clock. */
internal object AvcTransportInput {
    class Opened(val source: AvcArchiveSamples.SampleSource, val plan: AvcFragmentTiming.Plan,
                 val firstPtsUs: Long, val relativePtsInDecodeOrder: LongArray,
                 private val forkSource: () -> AvcArchiveSamples.SampleSource) {
        fun fork(): AvcArchiveSamples.SampleSource = forkSource()
    }

    enum class Proof {
        SEGMENT_DURATION, PACKET_ALIGNMENT, PACKET_HEADER, ADAPTATION_LENGTH, TS_CONTINUITY,
        TRACK_COUNT, TRACK_FORMAT, FORMAT_CHANGE, PES_HEADER, PES_LENGTH, PES_END, PES_PREFIX,
        SAMPLE_STORAGE, SAMPLE_METADATA, SAMPLE_GAP, PREFIX_TIMESTAMP, SAMPLE_COUNT, SYNC_FLAG,
        NAL_PREFIX, NAL_TYPE, INCOMPLETE_PICTURE, INITIAL_IDR, EXTRACTOR, AUDIO_CLOCK,
        COLOUR, CADENCE_AND_GROUPS, CLOCK_CONTINUITY, CAMERA_GROUPS
    }

    class Unsupported(val proof: Proof, cause: Exception? = null, val packetInfo: String = "") :
        IllegalArgumentException("Legacy AVC transport proof failed at ${proof.name}", cause)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun open(bytes: ByteArray, durationUs: Long, active: () -> Boolean): Opened {
        val accounting = MediaMemoryAccounting.process
        val owner = Any()
        accounting.record(owner, MediaMemoryAccounting.Kind.CLEAR_SOURCE, bytes.size.toLong())
        var video: AvcLegacyTsDemux.Video? = null
        var handedOff = false
        var proof = Proof.SEGMENT_DURATION
        try {
            val maximum = durationUs / 20_000L
            require(maximum in 2..100_000) { "Unsupported transport segment duration" }
            proof = Proof.EXTRACTOR
            val extracted = AvcLegacyTsDemux.read(bytes, maximum.toInt(), active)
            video = extracted
            // PDT anchors the first programme sample. A muxed segment with
            // preceding audio does not independently establish that origin.
            proof = Proof.AUDIO_CLOCK
            require(extracted.firstAudioPtsUs.all { it >= extracted.firstPtsUs }) {
                "Transport audio precedes the independent video clock anchor"
            }
            proof = Proof.COLOUR
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                extracted.format.width, extracted.format.height)
            extracted.format.initializationData.forEachIndexed { i, coded ->
                format.setByteBuffer("csd-$i", ByteBuffer.wrap(coded))
            }
            requireSdrColor(format)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            proof = Proof.CADENCE_AND_GROUPS
            val samples = extracted.samples.map {
                AvcFragmentTiming.TransportSample(Math.subtractExact(it.ptsUs, extracted.firstPtsUs),
                    it.size.toLong(), it.sync)
            }
            require(durationUs % samples.size == 0L && durationUs / samples.size in setOf(20_000L, 40_000L)) {
                "Transport duration $durationUs us disagrees with ${samples.size} video samples"
            }
            val table = AvcFragmentTiming.transportTable(durationUs, samples)
            val plan = AvcFragmentTiming.readReceipt(requireNotNull(NativeAvcSequence.planFragment(table)) {
                "Transport timestamps do not form complete independent groups"
            })
            val cursor = TransportSamples(extracted, format, owner)
            return Opened(cursor, plan, extracted.firstPtsUs, LongArray(samples.size) { samples[it].ptsUs },
                cursor::fork)
                .also { handedOff = true }
        } catch (failure: Unsupported) {
            throw failure
        } catch (failure: IllegalArgumentException) {
            throw Unsupported(proof, failure)
        } catch (failure: java.io.IOException) {
            throw Unsupported(proof, failure)
        } finally {
            if (!handedOff) {
                video?.storage?.fill(0)
                accounting.record(owner, MediaMemoryAccounting.Kind.CLEAR_SOURCE, 0L)
            }
        }
    }

    private class TransportSamples(private val video: AvcLegacyTsDemux.Video,
                                   private val format: MediaFormat,
                                   private val owner: Any?,
                                   private val parentCurrent: () -> Boolean = { true }) : AvcArchiveSamples.SampleSource {
        private var index = 0
        @Volatile private var closed = false
        private val sample get() = video.samples.getOrNull(index).takeIf { clear }
        override val clear get() = !closed && parentCurrent()
        override val sampleTrackIndex get() = if (sample != null) 0 else -1
        override val sampleTime get() = sample?.let { Math.subtractExact(it.ptsUs, video.firstPtsUs) } ?: -1L
        override val sampleSize get() = sample?.size?.toLong() ?: -1L
        override val sampleFlags get() = if (sample?.sync == true) MediaExtractor.SAMPLE_FLAG_SYNC else 0
        override fun getTrackFormat(track: Int): MediaFormat {
            require(clear && track == 0)
            return format
        }
        override fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
            check(clear)
            val current = sample ?: return -1
            buffer.position(offset)
            buffer.put(video.storage, current.offset, current.size)
            return current.size
        }
        override fun advance(): Boolean {
            check(clear)
            if (sample == null) return false
            index++
            return sample != null
        }
        override fun close() {
            if (closed) return
            closed = true
            if (owner != null) {
                video.storage.fill(0)
                MediaMemoryAccounting.process.record(owner, MediaMemoryAccounting.Kind.CLEAR_SOURCE, 0L)
            }
        }
        fun fork(): AvcArchiveSamples.SampleSource {
            check(clear && owner != null)
            return TransportSamples(video, format, null) { clear }
        }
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
            sps.colorTransfer == C.COLOR_TRANSFER_SDR) {
            "Expected limited-range BT.709 SDR in transport SPS, found ${sps.colorSpace}/${sps.colorRange}/${sps.colorTransfer}"
        }
    }
}
