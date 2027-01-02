package app.grandvisor

import android.content.Context
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import app.grandvisor.scene.AtlasReleaseClock
import app.grandvisor.scene.OwnedCodecAdapterFactory
import app.grandvisor.tiled.HevcBitstream
import app.grandvisor.tiled.HevcParameterSets

/**
 * Picks which frames a sped-up feed shows, evenly, so it hands the screen no more frames a
 * second than at normal speed. Tiles draw their pictures through the app (so they can overlap),
 * and the app redraws only so many times a second: three feeds at 1.5× outran it, and the
 * player then threw frames away wherever it fell behind, which looked choppy. Skipping the
 * same share of frames every time keeps the motion steady.
 */
internal class FrameThinner {
    private var lastPtsUs = C.TIME_UNSET
    private var nextDueUs = C.TIME_UNSET
    /** The stream's own time between frames, learnt from the frames themselves. */
    private var intervalUs = 0L
    private var previousCapFps = Float.NaN

    fun estimatedSourceFps(): Double = if (intervalUs > 0L) 1_000_000.0 / intervalUs else 0.0

    fun reset() {
        lastPtsUs = C.TIME_UNSET
        nextDueUs = C.TIME_UNSET
        intervalUs = 0L
        previousCapFps = Float.NaN
    }

    /**
     * outputCapFps is the presentation capability, NOT the media timebase.
     * The default remains source-fps bounded for legacy callers and multiple
     * decoder mode. Composed SINGLE may use 75fps at 1.5x on a cool 120Hz phone.
     */
    fun keep(ptsUs: Long, speed: Float, outputCapFps: Float = Float.NaN): Boolean {
        val last = lastPtsUs
        lastPtsUs = ptsUs
        if (last != C.TIME_UNSET && ptsUs < last) {
            // Went back (a seek, or a new stream): start over.
            nextDueUs = C.TIME_UNSET
        } else if (last != C.TIME_UNSET) {
            val gap = ptsUs - last
            if (gap in 1..MAX_INTERVAL_US && (intervalUs == 0L || gap < intervalUs)) intervalUs = gap
        }
        if(speed<=THIN_ABOVE){
            // At 1x there is no thinning schedule to calculate or carry.
            nextDueUs=C.TIME_UNSET
            previousCapFps=Float.NaN
            return true
        }
        // At an adaptive-mode/thermal change, restart the skip schedule at the
        // next real picture. Never carry a stale 50fps skip deadline into 75fps.
        val fallback = if (intervalUs > 0L) 1_000_000f / intervalUs else 0f
        val cap = outputCapFps.takeIf { it.isFinite() && it > 0f } ?: fallback
        if (cap > 0f && (!previousCapFps.isFinite() ||
                kotlin.math.abs(cap - previousCapFps) >= 0.5f)) {
            nextDueUs = C.TIME_UNSET
            previousCapFps = cap
        }
        val step = if (cap > 0f)
            ((1_000_000.0 * speed / cap).toLong()).coerceAtLeast(intervalUs)
        else (intervalUs * speed).toLong()
        val due = nextDueUs
        if (intervalUs == 0L || due == C.TIME_UNSET) {
            nextDueUs = ptsUs + step
            return true
        }
        if (ptsUs < due - intervalUs / 2) return false
        // After a gap (frames the player skipped itself), count on from this one.
        nextDueUs = if (due + step <= ptsUs) ptsUs + step else due + step
        return true
    }

    private companion object {
        const val THIN_ABOVE = 1.15f
        const val MAX_INTERVAL_US = 100_000L
    }
}

/** Media3 reports the cropped display size. The decoder still needs the full coded picture. */
internal fun croppedHevcCodedSize(format: Format): Pair<Int, Int>? {
    if (format.sampleMimeType != MimeTypes.VIDEO_H265 || format.width <= 0 || format.height <= 0) return null
    return format.initializationData.asSequence()
        .flatMap { csd -> runCatching { HevcBitstream.splitAnnexB(csd) }.getOrDefault(emptyList()).asSequence() }
        .filter { it.type == 33 }
        .mapNotNull { runCatching { HevcParameterSets.parseSps(it.bytes) }.getOrNull() }
        .firstOrNull { sps -> sps.displayWidth == format.width && sps.displayHeight == format.height &&
            (sps.width > sps.displayWidth || sps.height > sps.displayHeight) }
        ?.let { it.width to it.height }
}

/**
 * Amlogic maximum coded dimensions may be absent from Media3's MediaFormat.
 * Never call getInteger(KEY_MAX_*) on a key that is not present; also never
 * shrink an existing maximum. This is a decoder configuration, not a crop.
 */
internal fun effectiveHevcCodedMaximum(actual: Int, advertised: Int?): Int =
    maxOf(actual, advertised?.takeIf { it > 0 } ?: 0)

/** Compare actual SPS coded pictures, not just equal cropped display rectangles. */
internal fun tclCodedSizeChanged(oldFormat: Format, newFormat: Format): Boolean {
    if (oldFormat.width <= 0 || oldFormat.height <= 0 ||
        newFormat.width <= 0 || newFormat.height <= 0) return false
    val oldCoded = croppedHevcCodedSize(oldFormat) ?: (oldFormat.width to oldFormat.height)
    val newCoded = croppedHevcCodedSize(newFormat) ?: (newFormat.width to newFormat.height)
    return oldCoded != newCoded
}

/** The usual video renderer, showing only the frames [FrameThinner] keeps. */
@OptIn(UnstableApi::class)
internal class ArchiveRendererState(val current: () -> app.grandvisor.tiled.HevcArchiveVodSession?) {
    @Volatile var terminal = false
    val readAhead = ArchiveCameraReadAhead()
    val releaseClock = AtlasReleaseClock()
    val rawTiming = CodecReleaseTiming()
    var onRendererReset: (() -> Unit)? = null

    // Called on the renderer looper, after any late pre-seek output. An
    // application-looper seek notification alone can arrive too early.
    fun rendererReset() {
        releaseClock.reset()
        rawTiming.resetEpoch()
        onRendererReset?.invoke()
    }
}

private class ThinningVideoRenderer(
    context: Context,
    selector: MediaCodecSelector,
    joiningMs: Long,
    fallback: Boolean,
    handler: Handler?,
    listener: VideoRendererEventListener?,
    private val outputCadence: AdaptivePlaybackCadenceObserver,
    private val archive: ArchiveRendererState?,
) : MediaCodecVideoRenderer(
    context, ComposedCodecBufferFactory(
        if (archive == null) DefaultMediaCodecAdapterFactory(context)
        else OwnedCodecAdapterFactory(context, DefaultMediaCodecAdapterFactory(context), audio = false,
            onNewCodec = archive::rendererReset, directTerminal = { archive.terminal }),
        outputCadence, archive?.readAhead),
    selector, joiningMs, fallback, handler, listener,
    DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
) {
    private val thinner = FrameThinner()

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val graph = archive?.current?.invoke()
        if (archive != null) {
            // Bound codec input lead while measuring catch-up. The usual recent-output,
            // clock-progress and 300 ms reserve checks still gate every deferral.
            val trialUntil = graph?.trialPacingUntilMs ?: 0L
            val untilMs = maxOf(graph?.editReadAheadUntilMs ?: 0L, trialUntil)
            val active = graph != null && untilMs > elapsedRealtimeUs / 1000L &&
                !graph.programmeRecovering(elapsedRealtimeUs / 1000L) &&
                !archive.terminal && playbackSpeed == 1f &&
                state == androidx.media3.exoplayer.Renderer.STATE_STARTED
            // A single render can queue several inputs. Carry the known cut in
            // renderer time so each dequeue sees the advancing input watermark.
            archive.readAhead.apply {
                request=graph?.catchUpRequest
                offsetUs=streamOffsetUs
                rendererUs=positionUs
                advancing= !archive.terminal && playbackSpeed==1f &&
                    state==androidx.media3.exoplayer.Renderer.STATE_STARTED
            }
            val probe = active && (CameraPacing.enabled ||
                trialUntil > elapsedRealtimeUs / 1000L && !CameraPacing.comparing)
            val offset = streamOffsetUs
            val cutUs = if (active && !probe && !CameraPacing.comparing &&
                offset != androidx.media3.common.C.TIME_UNSET && offset >= 0 && graph != null) {
                val queue = graph.currentQueue()
                val preparedCut = graph.protectedPickerCut?.takeIf { it.expiresMs > elapsedRealtimeUs / 1000L }
                CameraPacing.unreadCut(graph.rendererReadUs, queue.cuts, queue.parents, preparedCut?.positionUs)
                    ?.takeIf { it < Long.MAX_VALUE - offset }?.plus(offset)
            } else null
            // Until the next IDR is claimed, keep the previous GOP short
            // enough to reconstruct. Reuse the healthy pending-edit window
            // and stop on reset, underrun, loss of output or expiry.
            val pending = active && graph != null && graph.lateEditUntilMs > elapsedRealtimeUs / 1000L &&
                !probe && !CameraPacing.comparing
            val recovery = pending && graph != null && graph.frameRate == 50.0 && graph.recoveryThermalRoom &&
                offset >= 0L && graph.rendererReadUs >= 0L && cutUs != null
            archive.readAhead.begin(positionUs, elapsedRealtimeUs, untilMs, probe || cutUs != null,
                readingPositionUs, cutUs, allowLate = pending, recovery = recovery)
        }
        super.render(positionUs, elapsedRealtimeUs)
        // BaseRenderer includes the stream offset in its high-water mark.
        // This is a veto only. ChunkSampleStream still owns the discard.
        if (graph != null && graph === archive.current()) {
            val read = readingPositionUs
            val offset = streamOffsetUs
            graph.rendererReadUs = if (read == Long.MIN_VALUE || read < offset ||
                offset == androidx.media3.common.C.TIME_UNSET) -1L else read - offset
        }
    }

    override fun onQueueInputBuffer(buffer: androidx.media3.decoder.DecoderInputBuffer) {
        super.onQueueInputBuffer(buffer)
        val format = codecInputFormat
        if (format?.sampleMimeType == MimeTypes.VIDEO_H264 && (DiagnosticLogs.recording || outputCadence.observeArchiveAvc) &&
            format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE &&
            !buffer.isEncrypted && !buffer.isEndOfStream &&
            outputStreamOffsetUs != C.TIME_UNSET) {
            outputCadence.avcWindow.sample(buffer.timeUs - outputStreamOffsetUs,
                buffer.isKeyFrame, format.width, format.height)
        } else if (outputCadence.avcWindow.collecting) {
            outputCadence.avcWindow.reset()
        }
    }

    override fun onDisabled() {
        outputCadence.avcWindow.reset()
        try {
            // A terminal archive has no next stream. Release on the renderer
            // thread before the default disable path can flush a dying codec.
            if (archive?.terminal == true && codec != null) releaseCodec()
        } finally {
            super.onDisabled()
        }
    }

    private val isTv = (context.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager)
        ?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

    override fun getCodecMaxValues(codecInfo: MediaCodecInfo, format: Format,
        streamFormats: Array<out Format>): CodecMaxValues {
        val initial = super.getCodecMaxValues(codecInfo, format, streamFormats)
        outputCadence.archiveLimits = null
        if (app.grandvisor.tiled.ClearAtlasCodecIdentity.session(format.id) == null ||
            !codecInfo.hardwareAccelerated || !codecInfo.adaptive || codecInfo.secure ||
            format.drmInitData != null || format.sampleMimeType != "video/hevc" ||
            isTv && codecInfo.name.startsWith("OMX.amlogic.hevc.", ignoreCase = true)) return initial
        val caps = codecInfo.capabilities?.videoCapabilities ?: return initial
        val session = archive?.current?.invoke()?.takeIf { it.codecFormatId == format.id }
        val rate = AdaptiveCodecEnvelope.playbackRate(
            (streamFormats.asSequence() + format).map { it.frameRate }, session?.frameRate
        ) ?: return initial
        val size = runCatching {
            AdaptiveCodecEnvelope.choose(initial.width, initial.height, caps.supportedWidths.upper,
                caps.widthAlignment, caps.heightAlignment,
                { w -> caps.getSupportedHeightsFor(w).upper },
                { w, h -> caps.areSizeAndRateSupported(w, h, rate) })
        }.getOrNull() ?: return initial
        val envelope = format.buildUpon().setWidth(size.first).setHeight(size.second)
            .setMaxInputSize(Format.NO_VALUE).build()
        val bytes = maxOf(initial.inputSize, getMaxInputSize(codecInfo, envelope))
        if (bytes <= 0) return initial
        outputCadence.archiveLimits = AdaptivePlaybackCadenceObserver.AdaptiveLimits(
            codecInfo.name, size.first, size.second, bytes)
        return CodecMaxValues(size.first, size.second, bytes)
    }

    override fun getMediaCodecConfiguration(
        codecInfo: MediaCodecInfo, format: Format, crypto: MediaCrypto?, codecOperatingRate: Float,
    ): MediaCodecAdapter.Configuration {
        val configuration = super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate)
        if (!isTclG09() || !codecInfo.name.startsWith("OMX.amlogic.hevc.", ignoreCase = true)) return configuration
        val (width, height) = croppedHevcCodedSize(format) ?: return configuration
        configuration.mediaFormat.apply {
            setInteger(MediaFormat.KEY_WIDTH, width)
            setInteger(MediaFormat.KEY_HEIGHT, height)
            // OMX.amlogic.hevc.* on TCL can omit KEY_MAX_WIDTH/HEIGHT.
            // Accessing absent keys throws and used to abort video activation.
            val previousMaxWidth = if (containsKey(MediaFormat.KEY_MAX_WIDTH))
                runCatching { getInteger(MediaFormat.KEY_MAX_WIDTH) }.getOrNull() else null
            val previousMaxHeight = if (containsKey(MediaFormat.KEY_MAX_HEIGHT))
                runCatching { getInteger(MediaFormat.KEY_MAX_HEIGHT) }.getOrNull() else null
            setInteger(MediaFormat.KEY_MAX_WIDTH, effectiveHevcCodedMaximum(width, previousMaxWidth))
            setInteger(MediaFormat.KEY_MAX_HEIGHT, effectiveHevcCodedMaximum(height, previousMaxHeight))
        }
        android.util.Log.i("PitwallVideo", "TCL_CODED_PICTURE coded=${width}x$height display=${format.width}x${format.height}")
        return configuration
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        super.onOutputFormatChanged(format, mediaFormat)
        if (outputCadence.composedSingle && DiagnosticLogs.recording) {
            val reported = runCatching {
                mediaFormat?.takeIf { it.containsKey(MediaFormat.KEY_LOW_LATENCY) }
                    ?.getInteger(MediaFormat.KEY_LOW_LATENCY)?.toString()
            }.getOrNull() ?: "UNREPORTED"
            fun output(key: String): String = runCatching { mediaFormat?.getInteger(key)?.toString() }.getOrNull() ?: "UNREPORTED"
            android.util.Log.i("PitwallGraphics", "CODEC_LOW_LATENCY_OUTPUT reported=$reported vendorPoolBytes=NOT_MEASURED")
            android.util.Log.i("PitwallGraphics", "CODEC_OUTPUT_FORMAT display=${format.width}x${format.height} " +
                "width=${output("width")} height=${output("height")} stride=${output("stride")} sliceHeight=${output("slice-height")} " +
                "crop=${output("crop-left")},${output("crop-top")},${output("crop-right")},${output("crop-bottom")} " +
                "colorFormat=${output("color-format")} colorStandard=${output("color-standard")} " +
                "colorTransfer=${output("color-transfer")} colorRange=${output("color-range")} allocationBytes=NOT_MEASURED")
        }
    }

    override fun canReuseCodec(codecInfo: MediaCodecInfo, oldFormat: Format, newFormat: Format,
        isAdaptiveFormatChange: Boolean): DecoderReuseEvaluation {
        // Media3 1.11.1 includes the adaptive-format-change flag in the base
        // renderer's codec-reuse evaluation. Preserve its reasoning before
        // enforcing TCL coded SPS resolution changes as a hard recreate.
        val reuse = super.canReuseCodec(codecInfo, oldFormat, newFormat, isAdaptiveFormatChange)
        if (isTv && codecInfo.name.startsWith("OMX.amlogic.hevc.", ignoreCase = true) &&
            tclCodedSizeChanged(oldFormat, newFormat)) {
            android.util.Log.i("PitwallVideo", "RECREATE_ON_SIZE_CHANGE codec=${codecInfo.name} " +
                "${oldFormat.width}x${oldFormat.height} -> ${newFormat.width}x${newFormat.height}")
            return DecoderReuseEvaluation(codecInfo.name, oldFormat, newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                reuse.discardReasons or DecoderReuseEvaluation.DISCARD_REASON_VIDEO_RESOLUTION_CHANGED)
        }
        return reuse
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean,
        sampleStreamIsResetToKeyFrame: Boolean) {
        outputCadence.bakedSurfaceProbe?.cancel()
        // Media3 1.11.1 tracks keyframe-reset seeks to avoid briefly showing
        // stale frames. Forward the new flag before resetting local thinning.
        outputCadence.avcWindow.reset()
        archive?.readAhead?.reset()
        archive?.current?.invoke()?.apply {
            rendererReadUs = -1L
            editReadAheadUntilMs = 0L
            lateEditUntilMs = 0L
        }
        archive?.rendererReset()
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
        thinner.reset()
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        archive?.readAhead?.output(android.os.SystemClock.elapsedRealtimeNanos() / 1000L)
        if (thinner.keep(presentationTimeUs, playbackSpeed,
                if(playbackSpeed<=1.15f)Float.NaN else outputCadence.outputFps(thinner.estimatedSourceFps(), playbackSpeed))) {
            super.renderOutputBufferV21(codec, index, presentationTimeUs,
                archive?.releaseClock?.submitMetadata(presentationTimeUs, releaseTimeNs) ?: releaseTimeNs)
            // MediaCodecVideoRenderer passes the stream-adjusted sample time.
            // Count a surface submission only after releaseOutputBuffer succeeds.
            outputCadence.bakedSurfaceProbe?.submitted(presentationTimeUs, releaseTimeNs, System.nanoTime())
        }
        else skipOutputBuffer(codec, index, presentationTimeUs)
    }

    @Deprecated("Deprecated in Java")
    override fun renderOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
        archive?.readAhead?.output(android.os.SystemClock.elapsedRealtimeNanos() / 1000L)
        if (thinner.keep(presentationTimeUs, playbackSpeed,
                if(playbackSpeed<=1.15f)Float.NaN else outputCadence.outputFps(thinner.estimatedSourceFps(), playbackSpeed)))
            @Suppress("DEPRECATION") super.renderOutputBuffer(codec, index, presentationTimeUs)
        else skipOutputBuffer(codec, index, presentationTimeUs)
    }
}

/** The usual renderers, with the video one thinning frames when sped up. */
@OptIn(UnstableApi::class)
internal class ThinningRenderersFactory(
    context: Context,
    private val outputCadence: AdaptivePlaybackCadenceObserver = AdaptivePlaybackCadenceObserver(context),
    private val programmeTrace: ProgrammeSinkTrace? = null,
    private val archive: ArchiveRendererState? = null,
) : DefaultRenderersFactory(context) {
    private val ownerContext = context.applicationContext

    // The video renderer supplies its own adapter above. The default audio
    // renderer uses this factory and retains its usual codec policy.
    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory {
        val fallback = super.getCodecAdapterFactory()
        return if (archive == null) fallback else OwnedCodecAdapterFactory(ownerContext, fallback, audio = true)
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParameters: Boolean): androidx.media3.exoplayer.audio.AudioSink? {
        val trace = programmeTrace ?: return super.buildAudioSink(context, enableFloatOutput,
            enableAudioOutputPlaybackParameters)
        // Media3 1.11.1 targets 500 ms. Give PCM another 90 ms of capacity
        // across composition bursts without changing passthrough or offload.
        val buffers = DefaultAudioTrackBufferSizeProvider.Builder()
            .setTargetPcmBufferDurationUs(590_000).build()
        val sink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
            .setAudioTrackBufferSizeProvider(buffers)
            .build()
        return ObservedProgrammeSink(sink, trace)
    }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        out.add(ThinningVideoRenderer(context, mediaCodecSelector, allowedVideoJoiningTimeMs,
            enableDecoderFallback, eventHandler, eventListener, outputCadence, archive))
    }
}
