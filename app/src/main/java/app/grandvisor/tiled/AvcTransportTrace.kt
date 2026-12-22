package app.grandvisor.tiled

import app.grandvisor.DiagnosticLogs
import androidx.media3.common.Format
import java.util.concurrent.atomic.AtomicLong

/** Only created while recording clear, unencrypted MPEG-TS. Emit one bounded
 * record directly to the diagnostic writer. Logcat truncates long CSD/tables.
 * No URLs, sample payloads, SEI, codec buffers or exception messages. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AvcTransportTrace @androidx.annotation.VisibleForTesting internal constructor(
    private val epoch: Int, private val context: String,
) {
    private val began = System.nanoTime()
    private var videoPid = -1
    private var headers = "headers=UNAVAILABLE"
    private var samples = "frames=UNAVAILABLE"
    private var cursor = -1L
    private var packet = -1
    private var stage = "VALIDATE"
    private var plan = "colour=UNRESOLVED"

    fun packetAt(index: Int) { packet = index }
    fun extracting(position: Long) {
        stage = "DEMUX"
        cursor = position
        // The extractor reads ahead so this position is not the packet at fault.
        packet = -1
    }

    fun format(pid: Int, value: Format) {
        videoPid = pid
        val csd = value.initializationData
        val sps = parameter(csd.getOrNull(0), 7)
        val pps = parameter(csd.getOrNull(1), 8)
        val c = value.colorInfo
        headers = "width=${value.width} height=${value.height} media3Space=${c?.colorSpace} " +
            "media3Range=${c?.colorRange} media3Transfer=${c?.colorTransfer} sps=$sps pps=$pps"
    }

    fun videoEnd() { stage = "PES_END" }

    fun timeline(frames: List<AvcLegacyTsDemux.Sample>, audio: List<Long>, partial: Boolean = false) {
        if (!partial) { stage = "TIMING"; packet = -1 }
        // Decode order, direct input to reconstruction of the native planner.
        val origin = frames.firstOrNull()?.ptsUs ?: 0L
        samples = buildString {
            append("partial=$partial frames=${frames.size} firstPtsUs=$origin audioPtsUs=${audio.take(16).joinToString(",")}")
            append(" tableCount=${minOf(frames.size, MAX_ROWS)} table=")
            for (i in 0 until minOf(frames.size, MAX_ROWS)) {
                val frame = frames[i]
                if (i > 0) append(',')
                append(frame.ptsUs - origin).append('/').append(frame.size).append('/').append(if (frame.sync) 1 else 0)
            }
        }
    }

    fun resolved(inferred: Boolean, timing: AvcFragmentTiming.Plan) {
        stage = "PLANNED"
        plan = "colour=${if (inferred) "HD_SDR_DEFAULT" else "SIGNALLED"} cadenceUs=${timing.cadenceUs} " +
            "gops=${timing.groups.size} largestGop=${timing.largestGroup}"
    }

    fun finish(bytes: ByteArray, durationUs: Long, error: Throwable?) {
        if (!DiagnosticLogs.recording || epoch != DiagnosticLogs.benchmarkLogEpoch) return
        DiagnosticLogs.appendMediaEvidence(epoch, record(bytes, durationUs, error))
    }

    @androidx.annotation.VisibleForTesting
    internal fun record(bytes: ByteArray, durationUs: Long, error: Throwable?): String {
        val proof = error as? AvcTransportInput.Unsupported
        val result = when (error) {
            null -> "PLANNED"
            is java.util.concurrent.CancellationException, is InterruptedException -> "CANCELLED"
            else -> "REJECTED"
        }
        val cause = error?.cause ?: error
        val code = cause?.javaClass?.simpleName ?: "NONE"
        val origin = cause?.stackTrace?.firstOrNull()
        val site = if (origin != null) "${origin.className}.${origin.methodName}:${origin.lineNumber}" else "NONE"
        val elapsed = (System.nanoTime() - began) / 1000
        val packetHeader = transportHeader(bytes, packet)
        val threadId = android.os.Process.myTid()
        return "AVC_TS_V1 $context tid=$threadId beginNs=$began elapsedUs=$elapsed " +
            "bytes=${bytes.size} durationUs=$durationUs result=$result traceStage=$stage " +
            "proof=${proof?.proof?.name ?: "NONE"} exception=$code site=$site${proof?.packetInfo.orEmpty()} " +
            "pidVideo=$videoPid readAheadBytes=$cursor packetIndex=$packet ts=$packetHeader $headers $plan $samples"
    }

    companion object {
        private val serial = AtomicLong()
        private const val MAX_ROWS = 1024
        private const val HEX = "0123456789abcdef"

        fun begin(camera: Int, index: Int, playlist: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist,
                  startUs: Long, phased: Boolean, attemptId: Int? = null): AvcTransportTrace? {
            if (!DiagnosticLogs.recording) return null
            val segment = playlist.segments.getOrNull(index) ?: return null
            if (playlist.protectionSchemes != null || segment.drmInitData != null ||
                segment.fullSegmentEncryptionKeyUri != null || segment.encryptionIV != null) return null
            return AvcTransportTrace(DiagnosticLogs.benchmarkLogEpoch,
                "id=${serial.incrementAndGet()} camera=$camera segment=$index phased=$phased " +
                    "attempt=$attemptId sequence=${playlist.mediaSequence + index} startUs=$startUs " +
                    "playlistUs=${playlist.startTimeUs} relativeUs=${segment.relativeStartTimeUs} " +
                    "discontinuity=${playlist.discontinuitySequence + segment.relativeDiscontinuitySequence}")
        }

        private fun hex(bytes: ByteArray, start: Int, length: Int) = buildString(length * 2) {
            for (i in start until start + length) {
                val b = bytes[i].toInt() and 255
                append(HEX[b shr 4]).append(HEX[b and 15])
            }
        }

        internal fun parameter(bytes: ByteArray?, type: Int): String {
            if (bytes == null || type !in 7..8 || bytes.size !in 5..4100 ||
                bytes[0].toInt() != 0 || bytes[1].toInt() != 0) return "UNAVAILABLE"
            val at = when {
                bytes[2].toInt() == 1 -> 3
                bytes[2].toInt() == 0 && bytes[3].toInt() == 1 -> 4
                else -> return "INVALID_PREFIX"
            }
            if ((bytes[at].toInt() and 0x9f) != type) return "INVALID_TYPE"
            for (i in at + 3 until bytes.size) {
                if (bytes[i].toInt() == 1 && bytes[i-1].toInt() == 0 && bytes[i-2].toInt() == 0)
                    return "MULTIPLE_NALS"
            }
            return hex(bytes, 0, bytes.size)
        }

        internal fun transportHeader(bytes: ByteArray, index: Int): String {
            if (index !in 0 until bytes.size / 188) return "UNAVAILABLE"
            val at = index * 188
            val flags = bytes[at + 3].toInt()
            if (bytes[at].toInt() != 0x47 || flags and 0xc0 != 0) return "UNAVAILABLE"
            // Four fixed header bytes, then adaptation length/flags if present.
            val n = if (flags and 0x20 == 0) 4 else if (bytes[at+4].toInt() == 0) 5 else 6
            return hex(bytes, at, n)
        }
    }
}
