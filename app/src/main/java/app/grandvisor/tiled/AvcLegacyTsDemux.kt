package app.grandvisor.tiled

import android.util.SparseArray
import app.grandvisor.tiled.AvcTransportInput.Proof
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.H264Reader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.SeiReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/** Demux one local clear AVC segment with one elementary video track.
 * All timestamps stay in the transport domain until the caller maps the HLS clock. */
@OptIn(UnstableApi::class)
internal object AvcLegacyTsDemux {
    private const val PACKET_BYTES = TsExtractor.TS_PACKET_SIZE
    private const val VIDEO_STREAM_ID_MIN = 0xe0
    private const val VIDEO_STREAM_ID_MAX = 0xef

    private fun verify(condition: Boolean, proof: Proof) {
        if (!condition) throw AvcTransportInput.Unsupported(proof)
    }

    data class Sample(val ptsUs: Long, val offset: Int, val size: Int, val sync: Boolean)
    class Video(val format: Format, val firstPtsUs: Long, val storage: ByteArray,
                val samples: List<Sample>, val firstAudioPtsUs: List<Long>)

    fun validatePackets(bytes: ByteArray, trace: AvcTransportTrace? = null, active: () -> Boolean) {
        verify(bytes.size >= PACKET_BYTES * 3 &&
            bytes.size % PACKET_BYTES == 0 && bytes.size <= F1HlsFeedCapture.MAX_MEDIA_BYTES, Proof.PACKET_ALIGNMENT)
        for (at in bytes.indices step PACKET_BYTES) {
            if (at % (PACKET_BYTES * 256) == 0) check(active())
            val header = bytes.u8(at + 3)
            trace?.packetAt(at / PACKET_BYTES)
            verify(bytes.u8(at) == 0x47 && bytes.u8(at + 1) and 0x80 == 0 &&
                header and 0xc0 == 0 && header and 0x30 != 0, Proof.PACKET_HEADER)
            if (header and 0x20 != 0) {
                val length = bytes.u8(at + 4)
                val payload = header and 0x10 != 0
                if (if (payload) length <= 182 else length == 183) continue
                val pid = ((bytes.u8(at + 1) and 31) shl 8) or bytes.u8(at + 2)
                val starts = bytes.u8(at + 1) and 0x40 != 0
                // Null PID is never routed to a track. Some older muxers also
                // count only the flags/clock of an adaptation-only packet and
                // leave the remaining 0xff stuffing outside its length.
                if (pid == 0x1fff && (!payload || !starts &&
                        paddingOnly(bytes, at + 4, at + PACKET_BYTES))) continue
                if (!starts && !payload && length < 183 &&
                    paddingOnly(bytes, at + 5 + length, at + PACKET_BYTES) &&
                    (length == 0 || adaptationFits(bytes, at + 5, at + 5 + length))) continue
                // An empty payload must still consume its continuity counter,
                // but cannot start a PES or prove the end of a picture.
                if (!starts && payload && length == 183 &&
                    adaptationFits(bytes, at + 5, at + PACKET_BYTES)) continue
                throw AvcTransportInput.Unsupported(Proof.ADAPTATION_LENGTH, packetInfo =
                    " packet=${at / PACKET_BYTES} pid=$pid payload=$payload start=$starts length=$length cc=${header and 15}")
            }
        }
    }

    fun read(bytes: ByteArray, maxSamples: Int, trace: AvcTransportTrace? = null, active: () -> Boolean): Video {
        require(maxSamples in 2..100_000)
        validatePackets(bytes, trace, active)
        var position = 0
        val reader = DataReader { target, offset, requested ->
            if (requested == 0) 0 else if (position == bytes.size) C.RESULT_END_OF_INPUT else {
                check(active())
                val count = minOf(requested, bytes.size - position)
                bytes.copyInto(target, offset, position, position + count)
                position += count
                count
            }
        }
        val output = VideoOutput(ByteArray(bytes.size), maxSamples, trace)
        val tracks = SegmentReaders()
        val extractor = TsExtractor(TsExtractor.MODE_SINGLE_PMT,
            TimestampAdjuster(TimestampAdjuster.MODE_NO_OFFSET), tracks)
        var transferred = false
        try {
            // The source is already a complete local segment. Do not activate
            // the file-mode duration scan or seek back through the input.
            val input = DefaultExtractorInput(reader, 0L, C.LENGTH_UNSET.toLong())
            val holder = PositionHolder()
            extractor.init(output)
            while (true) {
                check(active())
                trace?.extracting(input.position)
                when (extractor.read(input, holder)) {
                    Extractor.RESULT_CONTINUE -> Unit
                    Extractor.RESULT_END_OF_INPUT -> break
                    else -> error("Unexpected transport seek")
                }
            }
            verify(position == bytes.size && input.position == bytes.size.toLong(), Proof.PACKET_ALIGNMENT)
            trace?.videoEnd()
            verifyVideoEnd(bytes, output.pid, trace, active)
            tracks.finish()
            check(active())
            return output.finish(tracks.firstAudioTimes()).also { transferred = true }
        } catch (failure: Exception) {
            if (trace != null) output.partialTimeline()
            throw failure
        } finally {
            extractor.release()
            if (!transferred) output.storage.fill(0)
        }
    }

    private class SegmentReaders : TsPayloadReader.Factory {
        private var video: H264Reader? = null
        private val audio = ArrayList<AudioClock>()

        override fun createInitialPayloadReaders() = SparseArray<TsPayloadReader>()

        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? =
            when (streamType) {
                TsExtractor.TS_STREAM_TYPE_H264 -> {
                    verify(video == null, Proof.TRACK_COUNT)
                    H264Reader(SeiReader(emptyList(), MimeTypes.VIDEO_MP2T), false, true,
                        MimeTypes.VIDEO_MP2T).also { video = it }.let(::ScopedPesReader)
                }
                TsExtractor.TS_STREAM_TYPE_H262, TsExtractor.TS_STREAM_TYPE_H263,
                TsExtractor.TS_STREAM_TYPE_H265, TsExtractor.TS_STREAM_TYPE_DC2_H262 ->
                    throw AvcTransportInput.Unsupported(Proof.TRACK_COUNT)
                TsExtractor.TS_STREAM_TYPE_MPA, TsExtractor.TS_STREAM_TYPE_MPA_LSF,
                TsExtractor.TS_STREAM_TYPE_AAC_ADTS, TsExtractor.TS_STREAM_TYPE_AAC_LATM,
                TsExtractor.TS_STREAM_TYPE_AC3, TsExtractor.TS_STREAM_TYPE_E_AC3,
                TsExtractor.TS_STREAM_TYPE_AC4, TsExtractor.TS_STREAM_TYPE_MHAS,
                TsExtractor.TS_STREAM_TYPE_DTS, TsExtractor.TS_STREAM_TYPE_HDMV_DTS,
                TsExtractor.TS_STREAM_TYPE_DTS_HD, TsExtractor.TS_STREAM_TYPE_DTS_UHD ->
                    AudioClock().also { audio.add(it) }.let(::ScopedPesReader)
                else -> null
            }

        fun finish() = (video ?: throw AvcTransportInput.Unsupported(Proof.TRACK_COUNT)).endOfInputReached()
        fun firstAudioTimes() = audio.map { it.firstPtsUs ?: throw AvcTransportInput.Unsupported(Proof.AUDIO_CLOCK) }
    }

    private class AudioClock : ElementaryStreamReader {
        var firstPtsUs: Long? = null
            private set
        override fun createTracks(output: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) = Unit
        override fun seek() = Unit
        override fun packetStarted(pesTimeUs: Long, flags: Int) {
            if (firstPtsUs == null && pesTimeUs != C.TIME_UNSET) firstPtsUs = pesTimeUs
        }
        override fun consume(data: ParsableByteArray) = data.skipBytes(data.bytesLeft())
    }

    /** Keep the public PES parser but own the EOF decision. TsExtractor's file
     * heuristic reparses header scratch that may already hold PTS bytes. */
    private class ScopedPesReader(reader: ElementaryStreamReader) : TsPayloadReader by PesReader(reader) {
        override fun seek(): Nothing = throw AvcTransportInput.Unsupported(Proof.TS_CONTINUITY)
    }

    private class VideoOutput(val storage: ByteArray, private val maxSamples: Int,
                              private val trace: AvcTransportTrace?) : ExtractorOutput, TrackOutput {
        private var format: Format? = null
        private val samples = ArrayList<Sample>()
        private var written = 0
        private var lastSampleEnd = -1
        private var prefixStart = -1
        private var prefixPtsUs = C.TIME_UNSET
        private val prefixFlags = BooleanArray(3)
        var pid = -1
            private set

        override fun track(id: Int, type: Int): TrackOutput {
            verify(type == C.TRACK_TYPE_VIDEO && pid == -1 && id in 1..0x1ffe, Proof.TRACK_COUNT)
            pid = id
            return this
        }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
        fun partialTimeline() { trace?.timeline(samples, emptyList(), partial = true) }
        override fun format(format: Format) {
            verify(format.sampleMimeType == MimeTypes.VIDEO_H264 && format.drmInitData == null &&
                format.cryptoType == C.CRYPTO_TYPE_NONE &&
                format.width > 0 && format.height > 0 && format.initializationData.size == 2 &&
                format.initializationData.all { it.size in 5..4100 }, Proof.TRACK_FORMAT)
            trace?.format(pid, format)
            val previous = this.format
            verify(previous == null || (previous.width == format.width && previous.height == format.height &&
                previous.initializationData.zip(format.initializationData).all { (left, right) -> left.contentEquals(right) }), Proof.FORMAT_CHANGE)
            this.format = format
        }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            error("Expected buffered AVC output")

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            verify(sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN && length in 0..storage.size - written, Proof.SAMPLE_STORAGE)
            data.readBytes(storage, written, length)
            written += length
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            verify(cryptoData == null && (flags == 0 || flags == C.BUFFER_FLAG_KEY_FRAME) &&
                size > 0 && offset >= 0 && size <= written - offset &&
                timeUs != C.TIME_UNSET, Proof.SAMPLE_METADATA)
            val start = written - offset - size
            verify(lastSampleEnd == -1 || lastSampleEnd == start, Proof.SAMPLE_GAP)
            lastSampleEnd = start + size
            val nalType = firstVclType(start, lastSampleEnd)
            if (nalType == null) {
                // With explicit AUD + slice-header detection, Media3 can
                // report the AUD (and configuration) as a prefix-only sample.
                // Keep it with the picture that has the exact same timestamp.
                verify(flags == 0 && (prefixStart == -1 || prefixPtsUs == timeUs), Proof.PREFIX_TIMESTAMP)
                if (prefixStart == -1) {
                    prefixStart = start
                    prefixPtsUs = timeUs
                }
                return
            }
            verify(samples.size < maxSamples, Proof.SAMPLE_COUNT)
            verify(prefixStart == -1 || prefixPtsUs == timeUs, Proof.PREFIX_TIMESTAMP)
            val sync = nalType == NalUnitUtil.H264_NAL_UNIT_TYPE_IDR
            verify(sync == (flags == C.BUFFER_FLAG_KEY_FRAME), Proof.SYNC_FLAG)
            val pictureStart = if (prefixStart == -1) start else prefixStart
            samples.add(Sample(timeUs, pictureStart, lastSampleEnd - pictureStart, sync))
            prefixStart = -1
        }

        private fun firstVclType(start: Int, end: Int): Int? {
            NalUnitUtil.clearPrefixFlags(prefixFlags)
            var at = NalUnitUtil.findNalUnit(storage, start, end, prefixFlags)
            verify(at in start..start + 1 && at + 3 < end, Proof.NAL_PREFIX)
            while (at + 3 < end) {
                val type = NalUnitUtil.getNalUnitType(storage, at)
                if (type in 1..5) return type
                verify(type in 6..9 || type == 12, Proof.NAL_TYPE)
                at = NalUnitUtil.findNalUnit(storage, at + 4, end, prefixFlags)
            }
            return null
        }

        fun finish(audioTimes: List<Long>): Video {
            verify(samples.size >= 2, Proof.SAMPLE_COUNT)
            verify(samples.first().sync, Proof.INITIAL_IDR)
            verify(prefixStart == -1 && lastSampleEnd == written, Proof.INCOMPLETE_PICTURE)
            return Video(format ?: throw AvcTransportInput.Unsupported(Proof.TRACK_FORMAT), samples.first().ptsUs, storage, samples, audioTimes)
        }
    }

    /** Check original video packets before asking the H.264 reader to close
     * its final access unit. A shortened final packet is required when PES
     * length is unbounded. An unknown ending is left to ordinary playback. */
    internal fun verifyVideoEnd(bytes: ByteArray, pid: Int, trace: AvcTransportTrace? = null, active: () -> Boolean) {
        verify(pid in 1..0x1ffe, Proof.TRACK_COUNT)
        // A PES header may cross TS packet boundaries. Retain only its fixed
        // nine bytes and count the optional fields against actual payload.
        val fixed = ByteArray(9)
        var received = 0
        var expected = 0
        var last = -1
        var stuffed = false
        fun finishPes(terminal: Boolean) {
            verify(received >= fixed.size, Proof.PES_HEADER)
            verify(received > fixed.size + fixed.u8(8), Proof.PES_HEADER)
            if (expected != 0) verify(received == expected, Proof.PES_LENGTH)
            else if (terminal) verify(stuffed, Proof.PES_END)
        }
        for (at in bytes.indices step PACKET_BYTES) {
            if (at % (PACKET_BYTES * 256) == 0) check(active())
            val high = bytes.u8(at + 1)
            if (((high and 0x1f) shl 8) or bytes.u8(at + 2) != pid) continue
            trace?.packetAt(at / PACKET_BYTES)
            val header = bytes.u8(at + 3)
            if (header and 0x10 == 0) continue
            if (last >= 0) {
                val previous = bytes.u8(last + 3) and 0x0f
                val counter = header and 0x0f
                if (counter == previous) {
                    // MODE_SINGLE_PMT drops duplicate continuity counters. Only
                    // accept a byte-identical retransmission of the same packet.
                    verify((0 until PACKET_BYTES).all { bytes[at + it] == bytes[last + it] }, Proof.TS_CONTINUITY)
                    continue
                }
                verify(counter == ((previous + 1) and 0x0f), Proof.TS_CONTINUITY)
            }
            if (header and 0x20 != 0 && bytes.u8(at + 4) == 183) {
                verify(last >= 0 && high and 0x40 == 0, Proof.TS_CONTINUITY)
                last = at
                continue
            }
            if (high and 0x40 != 0) {
                if (last >= 0) finishPes(false)
                received = 0
                expected = 0
            } else verify(last >= 0, Proof.PES_PREFIX)
            last = at
            val adaptation = if (header and 0x20 != 0) bytes.u8(at + 4) + 1 else 0
            val payload = at + 4 + adaptation
            val count = at + PACKET_BYTES - payload
            if (received < fixed.size) {
                val take = minOf(count, fixed.size - received)
                bytes.copyInto(fixed, received, payload, payload + take)
                if (received + take == fixed.size) {
                    verify(fixed.u8(0) == 0 && fixed.u8(1) == 0 && fixed.u8(2) == 1 &&
                        fixed.u8(3) in VIDEO_STREAM_ID_MIN..VIDEO_STREAM_ID_MAX &&
                        fixed.u8(6) and 0xc0 == 0x80, Proof.PES_HEADER)
                    val length = (fixed.u8(4) shl 8) or fixed.u8(5)
                    if (length != 0) expected = length + 6
                }
            }
            received += count
            verify(expected == 0 || received <= expected, Proof.PES_LENGTH)
            stuffed = adaptation == 1 || adaptation >= 2 && hasTrailingStuffing(bytes, at + 5, payload)
        }
        verify(last >= 0, Proof.PES_PREFIX)
        finishPes(true)
    }

    // Only for transport padding outside the declared fields of a
    // no-payload packet or a null PID. Some encoders zero the unused tail.
    // Never count padding here as a video PES boundary or as a sample.
    private fun paddingOnly(bytes: ByteArray, from: Int, end: Int): Boolean {
        if (from >= end) return false
        val value = bytes.u8(from)
        return (value == 0 || value == 0xff) && (from + 1 until end).all { bytes.u8(it) == value }
    }

    private fun hasTrailingStuffing(bytes: ByteArray, flagOffset: Int, payloadOffset: Int) =
        adaptationFits(bytes, flagOffset, payloadOffset, requireStuffing = true)

    private fun adaptationFits(bytes: ByteArray, flagOffset: Int, payloadOffset: Int,
                               requireStuffing: Boolean = false): Boolean {
        val flags = bytes.u8(flagOffset)
        // An empty flags byte alone consumes two bytes of padding. When
        // metadata is present, its bytes are not evidence of a shorter PES.
        // Walk fields in ISO 13818-1 order and require real 0xff stuffing
        // after them. Never search the picture bytes for a padding pattern.
        var from = flagOffset + 1
        // Discontinuity, random access and ES priority do not carry
        // extra fields. They are not evidence that a video PES is complete.
        if (from == payloadOffset) return flags == 0 || (!requireStuffing && flags and 0x1f == 0)
        if (flags and 0x10 != 0) from += 6 // PCR
        if (flags and 0x08 != 0) from += 6 // OPCR
        if (flags and 0x04 != 0) from++ // splice countdown
        if (flags and 0x02 != 0) {
            if (from >= payloadOffset) return false
            from += 1 + bytes.u8(from)
        }
        if (flags and 0x01 != 0) {
            if (from >= payloadOffset) return false
            from += 1 + bytes.u8(from)
        }
        return (from < payloadOffset || !requireStuffing && from == payloadOffset) && (from until payloadOffset).all { bytes.u8(it) == 0xff }
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
}
