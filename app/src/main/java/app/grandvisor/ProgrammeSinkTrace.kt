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
    private var pauses = 0L
    private var flushes = 0L
    private var discontinuities = 0L
    private var regressions = 0L
    private var lastWriteUs = -1L

    @Synchronized fun attach(): Long {
        owner = serial.incrementAndGet()
        positionUs = -1
        sampledNs = -1
        lastWriteUs = -1
        acceptedBytes = 0
        return owner
    }
    @Synchronized fun position(id: Long, us: Long, now: Long) {
        if (id != owner || us < 0) return
        if (us < positionUs || now <= sampledNs) regressions++
        positionUs = us
        sampledNs = now
    }
    @Synchronized fun write(id: Long, bytes: Int, pts: Long) {
        if (id != owner || bytes <= 0) return
        acceptedBytes += bytes
        lastWriteUs = pts
    }
    @Synchronized fun pause(id: Long) { if (owner == id) pauses++ }
    @Synchronized fun flush(id: Long) { if (owner == id) flushes++ }
    @Synchronized fun discontinuity(id: Long) { if (owner == id) discontinuities++ }
    @Synchronized fun snapshot() = JSONObject().put("scope","MEDIA3_SINK_NOT_ACOUSTIC")
        .put("owner",owner).put("acceptedBytes",acceptedBytes).put("positionUs",positionUs)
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
