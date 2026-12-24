package app.grandvisor

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Observe Media3 calls already made by the renderer. Never query the sink
 * from the application thread or call its clock a physical speaker sample. */
internal class ProgrammeSinkTrace {
    private var owner = 0L
    private var acceptedBytes = 0L
    private var positionUs = -1L
    private var sampledNs = -1L
    private var hasPositionBaseline = false
    private var pauses = 0L
    private var flushes = 0L
    private var discontinuities = 0L
    private var regressions = 0L
    private var lastWriteUs = -1L
    private var rate = 0
    private var frameBytes = 0
    private var pcmPts = -1L
    private var pcmBytes = 0L
    private var pcmEdges = 0L
    private var gapsOver20ms = 0L
    private var lastGapUs = 0L

    @Synchronized fun configurePcm(id: Long, sampleRate: Int, bytesPerFrame: Int) {
        if (id != owner) return
        rate = sampleRate
        frameBytes = bytesPerFrame
        pcmPts = -1L
    }

    @Synchronized fun attach(): Long {
        owner = serial.incrementAndGet()
        positionUs = -1
        sampledNs = -1
        hasPositionBaseline = false
        lastWriteUs = -1
        pcmPts = -1L
        rate = 0
        pcmEdges = 0
        gapsOver20ms = 0
        lastGapUs = 0
        acceptedBytes = 0
        return owner
    }
    @Synchronized fun position(id: Long, us: Long, now: Long) {
        if (id != owner || us < 0) return
        if ((hasPositionBaseline && us < positionUs) || now <= sampledNs) regressions++
        hasPositionBaseline = true
        positionUs = us
        sampledNs = now
    }
    @Synchronized fun write(id: Long, bytes: Int, pts: Long) {
        if (id != owner || bytes <= 0) return
        acceptedBytes += bytes
        lastWriteUs = pts
        if (rate <= 0 || frameBytes <= 0 || pts < 0) {
            pcmPts = -1L
            return
        }
        // Partial writes of one decoder buffer repeat its timestamp.
        if (pcmPts == pts) {
            pcmBytes += bytes
            return
        }
        if (pcmPts >= 0 && pcmBytes % frameBytes == 0L && pts > pcmPts) {
            val durationUs = (pcmBytes / frameBytes * 1_000_000L + rate / 2) / rate
            val gap = pts - pcmPts - durationUs
            pcmEdges++
            if (gap > 20_000L) {
                gapsOver20ms++
                lastGapUs = gap
            }
        }
        pcmPts = pts
        pcmBytes = bytes.toLong()
    }
    @Synchronized fun pause(id: Long) { if (owner == id) pauses++ }
    @Synchronized fun flush(id: Long) {
        if (owner != id) return
        flushes++
        resetMediaClock()
    }

    @Synchronized fun discontinuity(id: Long) {
        if (owner != id) return
        discontinuities++
        resetMediaClock()
    }

    // A seek can legitimately rewind the media PTS. Keep the previous
    // diagnostic sample and wall-clock ordering, but compare media positions
    // only once the renderer samples the current sink epoch.
    private fun resetMediaClock() {
        hasPositionBaseline = false
        pcmPts = -1L
    }
    @Synchronized fun snapshot() = JSONObject().put("scope","MEDIA3_SINK_NOT_ACOUSTIC")
        .put("owner",owner).put("acceptedBytes",acceptedBytes).put("positionUs",positionUs)
        .put("pcmEdges",pcmEdges).put("pcmGapsOver20ms",gapsOver20ms).put("lastPcmGapUs",lastGapUs)
        .put("sampledNs",sampledNs).put("lastWriteUs",lastWriteUs).put("pauses",pauses)
        .put("flushes",flushes).put("discontinuities",discontinuities).put("regressions",regressions)

    companion object {
        private val serial = AtomicLong()
        fun verdict(a: JSONObject?, b: JSONObject?): String {
            if (a == null || b == null) return "UNVERIFIED"
            fun integral(row: JSONObject, key: String) = row.opt(key) is Int || row.opt(key) is Long
            if (!integral(a,"owner") || !integral(b,"owner") || a.optLong("owner") <= 0 ||
                b.optLong("owner") <= 0) return "UNVERIFIED"
            if (a.optLong("owner") != b.optLong("owner")) return "OWNER_CHANGED"
            for (key in listOf("pauses","flushes","discontinuities","regressions","acceptedBytes","sampledNs","positionUs")) {
                if (!integral(a,key) || !integral(b,key)) return "UNVERIFIED"
                val before = a.optLong(key,-1)
                val after = b.optLong(key,-1)
                if (before < 0 || after < before) return "UNVERIFIED"
                when (key) {
                    "acceptedBytes","sampledNs","positionUs" -> if (after == before) return "NO_PROGRESS"
                    else -> if (after > before) return "DISRUPTION"
                }
            }
            return "ADVANCING"
        }
    }
}

@UnstableApi
internal class ObservedProgrammeSink(sink: AudioSink, private val trace: ProgrammeSinkTrace) :
    ForwardingAudioSink(sink) {
    private val id = trace.attach()
    override fun configure(config: AudioSink.AudioSinkConfig) {
        super.configure(config)
        val format = config.format
        val bytes = if (format.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW &&
            format.channelCount > 0 && androidx.media3.common.util.Util.isEncodingLinearPcm(format.pcmEncoding))
            androidx.media3.common.util.Util.getPcmFrameSize(format.pcmEncoding, format.channelCount) else 0
        trace.configurePcm(id,format.sampleRate,bytes)
    }
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val position = super.getCurrentPositionUs(sourceEnded)
        if (DiagnosticLogs.recording) trace.position(id, position, System.nanoTime())
        return position
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val start = buffer.position()
        val complete = super.handleBuffer(buffer,presentationTimeUs,encodedAccessUnitCount)
        if (DiagnosticLogs.recording) trace.write(id,buffer.position()-start,presentationTimeUs)
        return complete
    }
    override fun pause() { trace.pause(id); super.pause() }
    override fun flush() { trace.flush(id); super.flush() }
    override fun reset() { trace.flush(id); super.reset() }
    override fun handleDiscontinuity() { trace.discontinuity(id); super.handleDiscontinuity() }
}
