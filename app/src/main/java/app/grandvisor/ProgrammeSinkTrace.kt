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
    val recovery = ProgrammeRecovery()
    private var owner = 0L
    private var playing = false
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
    @Volatile var checkingCutReadAhead = false
        private set
    private var cutArmedNs = 0L
    private var pcmWrittenNs = 0L
    private var pcmWriteEndUs = -1L

    @Synchronized fun observeCutReadAhead(enabled: Boolean, nowNs: Long = 0L) {
        if (enabled) {
            cutArmedNs = nowNs
            pcmWrittenNs = 0L
            pcmWriteEndUs = -1L
        }
        checkingCutReadAhead = enabled
    }

    /** Lead already accepted by the running PCM sink, measured on its own
     * media clock. Encoded passthrough and an unobserved clock cannot qualify. */
    @Synchronized fun cutPcmLeadUs(nowNs: Long, maxAgeNs: Long): Long? {
        if (!checkingCutReadAhead || !hasPositionBaseline || pcmWriteEndUs < 0L ||
            sampledNs < cutArmedNs || pcmWrittenNs < cutArmedNs ||
            nowNs - sampledNs !in 0L..maxAgeNs || nowNs - pcmWrittenNs !in 0L..maxAgeNs) return null
        return (pcmWriteEndUs - positionUs).takeIf { it >= 0L }
    }

    @Synchronized fun configurePcm(id: Long, sampleRate: Int, bytesPerFrame: Int) {
        if (id != owner) return
        recovery.resetPcmProof()
        rate = sampleRate
        frameBytes = bytesPerFrame
        pcmPts = -1L
        pcmWrittenNs = 0L
        pcmWriteEndUs = -1L
    }

    @Synchronized fun attach(): Long {
        owner = serial.incrementAndGet()
        playing = false
        recovery.resetPcmProof()
        positionUs = -1
        sampledNs = -1
        hasPositionBaseline = false
        lastWriteUs = -1
        pcmPts = -1L
        pcmWrittenNs = 0L
        pcmWriteEndUs = -1L
        rate = 0
        pcmEdges = 0
        gapsOver20ms = 0
        lastGapUs = 0
        acceptedBytes = 0
        return owner
    }

    @Synchronized fun play(id: Long) {
        if (id == owner) playing = true
    }

    @Synchronized fun underrun(id: Long, nowMs: Long, bufferMs: Long) {
        if (id == owner && playing) recovery.underrun(nowMs, bufferMs)
    }

    @Synchronized fun position(id: Long, us: Long, now: Long, recoveryMs: Long = -1L) {
        if (id != owner || us < 0) return
        if ((hasPositionBaseline && us < positionUs) || now <= sampledNs) regressions++
        hasPositionBaseline = true
        positionUs = us
        sampledNs = now
        if (recoveryMs >= 0L) recovery.position(us, recoveryMs)
    }
    @Synchronized fun write(id: Long, bytes: Int, pts: Long, nowNs: Long = 0L, bufferLimit: Int = 0,
                            recoveryMs: Long = -1L) {
        if (id != owner || bytes <= 0) return
        acceptedBytes += bytes
        lastWriteUs = pts
        if (nowNs > 0L && rate > 0 && frameBytes > 0 && pts >= 0L && bufferLimit >= bytes) {
            val upperFrames = (bufferLimit.toLong() + frameBytes - 1L) / frameBytes
            val durationUs = (upperFrames * 1_000_000L + rate - 1L) / rate
            if (pts <= Long.MAX_VALUE - durationUs) {
                // Include the entire buffer, even if only a prefix has been
                // accepted. A cut must stay ahead of the next partial write.
                pcmWrittenNs = nowNs
                pcmWriteEndUs = maxOf(pcmWriteEndUs, pts + durationUs)
            }
        }
        if (rate <= 0 || frameBytes <= 0 || pts < 0) {
            pcmPts = -1L
            return
        }
        if (recoveryMs >= 0L) recovery.pcmWritten(pts, recoveryMs)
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
    @Synchronized fun pause(id: Long) {
        if (owner != id) return
        playing = false
        pauses++
        recovery.resetPcmProof()
    }
    @Synchronized fun flush(id: Long) {
        if (owner != id) return
        flushes++
        resetMediaClock()
    }

    @Synchronized fun reset(id: Long) {
        if (owner != id) return
        playing = false
        flush(id)
    }

    @Synchronized fun release(id: Long) {
        if (owner == id) playing = false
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
        recovery.resetPcmProof()
        hasPositionBaseline = false
        pcmPts = -1L
        pcmWrittenNs = 0L
        pcmWriteEndUs = -1L
    }
    data class Clock(val owner: Long, val positionUs: Long, val bytes: Long, val resets: Long)
    @Synchronized fun currentClock(nowNs: Long): Clock? =
        if (owner > 0 && hasPositionBaseline && positionUs >= 0 && nowNs - sampledNs in 0..750_000_000L)
            Clock(owner, positionUs, acceptedBytes, flushes + regressions + discontinuities)
        else null

    private data class Counters(val owner: Long, val bytes: Long, val position: Long, val sampled: Long,
                                val lastWrite: Long, val pauses: Long, val flushes: Long, val discontinuities: Long,
                                val regressions: Long, val pcmEdges: Long, val gaps: Long, val lastGap: Long)

    fun snapshot(): JSONObject {
        val sample = synchronized(this) {
            Counters(owner, acceptedBytes, positionUs, sampledNs, lastWriteUs, pauses, flushes,
                discontinuities, regressions, pcmEdges, gapsOver20ms, lastGapUs)
        }
        // JSON allocation on the controller must not hold the sink's write lock.
        return JSONObject().put("scope", "MEDIA3_SINK_NOT_ACOUSTIC")
            .put("owner", sample.owner).put("acceptedBytes", sample.bytes).put("positionUs", sample.position)
            .put("pcmEdges", sample.pcmEdges).put("pcmGapsOver20ms", sample.gaps).put("lastPcmGapUs", sample.lastGap)
            .put("sampledNs", sample.sampled).put("lastWriteUs", sample.lastWrite).put("pauses", sample.pauses)
            .put("flushes", sample.flushes).put("discontinuities", sample.discontinuities).put("regressions", sample.regressions)
    }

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
internal class ObservedProgrammeSink(
    sink: AudioSink,
    private val trace: ProgrammeSinkTrace,
    private val elapsedRealtimeMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) : ForwardingAudioSink(sink) {
    private val id = trace.attach()

    override fun setListener(listener: AudioSink.Listener) {
        super.setListener(object : AudioSink.Listener by listener {
            override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                // Gate optional work before Media3 posts the analytics event to the app looper.
                trace.underrun(id, elapsedRealtimeMs(), bufferSizeMs)
                listener.onUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
            }

            // Kotlin delegation does not forward Java interface defaults.
            override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) =
                listener.onPositionAdvancing(playoutStartSystemTimeMs)
            override fun onOffloadBufferEmptying() = listener.onOffloadBufferEmptying()
            override fun onOffloadBufferFull() = listener.onOffloadBufferFull()
            override fun onAudioSinkError(error: Exception) = listener.onAudioSinkError(error)
            override fun onAudioCapabilitiesChanged() = listener.onAudioCapabilitiesChanged()
            override fun onAudioTrackInitialized(config: AudioSink.AudioTrackConfig) =
                listener.onAudioTrackInitialized(config)
            override fun onAudioTrackReleased(config: AudioSink.AudioTrackConfig) = listener.onAudioTrackReleased(config)
            override fun onSilenceSkipped() = listener.onSilenceSkipped()
            override fun onAudioSessionIdChanged(audioSessionId: Int) = listener.onAudioSessionIdChanged(audioSessionId)
        })
    }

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
        val recovering = trace.recovery.observingPcm
        if (DiagnosticLogs.recording || trace.checkingCutReadAhead || recovering)
            trace.position(id, position, System.nanoTime(),
                if (recovering) elapsedRealtimeMs() else -1L)
        return position
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val cut = trace.checkingCutReadAhead
        val start = buffer.position()
        val limit = if (cut) buffer.limit() else 0
        val complete = super.handleBuffer(buffer,presentationTimeUs,encodedAccessUnitCount)
        val recovering = trace.recovery.observingPcm
        if (DiagnosticLogs.recording || cut || recovering) trace.write(id,buffer.position()-start,presentationTimeUs,
            if (cut) System.nanoTime() else 0L, limit,
            if (recovering) elapsedRealtimeMs() else -1L)
        return complete
    }
    override fun play() { trace.play(id); super.play() }
    override fun pause() { trace.pause(id); super.pause() }
    override fun flush() { trace.flush(id); super.flush() }
    override fun reset() { trace.reset(id); super.reset() }
    override fun release() { trace.release(id); super.release() }
    override fun handleDiscontinuity() { trace.discontinuity(id); super.handleDiscontinuity() }
}
