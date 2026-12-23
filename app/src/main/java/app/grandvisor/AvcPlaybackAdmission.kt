package app.grandvisor

import app.grandvisor.tiled.AvcCadence
import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import app.grandvisor.tiled.AvcRenditions
import app.grandvisor.tiled.NativeStitchingDeviceBudget
import app.grandvisor.tiled.ArchiveCameraChange

/** One bounded clear replay admission, independent of season, channel or phone model. */
internal object AvcPlaybackAdmission {
    const val CLOCK_SAMPLE_MS = 100L

    data class ClockSample(val positionUs: Long, val bufferedMs: Long, val observedNs: Long)

    fun canWaitForLaterCut(sample: ClockSample, nowNs: Long, lastPresentedUs: Long, cutUs: Long, parentEndUs: Long,
                           observedReadNs: Long, speed: Float, programmeReads: Int): Boolean {
        val ageNs = nowNs - sample.observedNs
        if (ageNs !in 0L..(2 * CLOCK_SAMPLE_MS * 1_000_000L) || observedReadNs <= 0 ||
            sample.positionUs < 0L || lastPresentedUs < 0L || cutUs < 0L || cutUs >= parentEndUs ||
            !PickerWarmSelectionPolicy.directVideoAllowed(sample.bufferedMs, speed, programmeReads)) return false
        val clockAdvanceUs = (ageNs / 1_000.0 * speed).toLong()
        if (sample.positionUs > Long.MAX_VALUE - clockAdvanceUs) return false
        val positionUs = maxOf(lastPresentedUs, sample.positionUs + clockAdvanceUs)
        val requiredUs = kotlin.math.ceil(observedReadNs / 1_000.0 * speed).toLong()
        val margin = (ArchiveCameraChange.UNREAD_MARGIN_US.toDouble() * speed).toLong()
        return cutUs - positionUs > margin && parentEndUs - cutUs - requiredUs > margin
    }

    data class Cost(val width: Int, val height: Int, val fps: Int, val pictures: Long,
                    val input: Long, val heap: Long, val total: Long, val codecRate: Int)

    // Allow one independently coded prediction chain to decode before
    // presentation, bounded to keep the existing programme in control.
    internal fun phaseLeadUs(pictures: List<Int>, periodsUs: List<Long>, speed: Float, minimumUs: Long): Long {
        require(pictures.isNotEmpty() && pictures.size == periodsUs.size && speed.isFinite() && speed > 0f)
        require(periodsUs.all(AvcCadence::valid) && pictures.all { it in 1..AvcCadence.MAX_PHASE_PICTURES })
        val longest = pictures.indices.maxOf { pictures[it] * periodsUs[it] }
        return (longest * speed.toDouble()).toLong().coerceIn(minimumUs, maxOf(minimumUs, 3_000_000L))
    }

    fun inputAllowance(bitrates: List<Int>, secondsUs: Long, embeddedInit: Boolean = false): Long {
        require(bitrates.size in 2..MAX_AVC_FEEDS && bitrates.all { it > 0 } && secondsUs > 0)
        return bitrates.sumOf {
            val estimate = (it * (secondsUs / 8_000_000.0) * 2).toLong()
            minOf(estimate, app.grandvisor.tiled.F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong()) +
                (if (embeddedInit) 0 else app.grandvisor.tiled.F1HlsFeedCapture.MAX_INIT_BYTES)
        }
    }

    fun cost(spans: List<AvcSampleWindow.Span>, secondsUs: Long, bitrates: List<Int>,
             outputWidth: Int, outputHeight: Int, speed: Float = 1f,
             usesTransportStream: Boolean = false): Cost? {
        if (!speed.isFinite() || speed <= 0f) return null
        if (spans.size !in 2..MAX_AVC_FEEDS || spans.size != bitrates.size || bitrates.any { it <= 0 } ||
            secondsUs <= 0 || outputWidth <= 0 || outputHeight <= 0) return null
        val first = spans.first()
        val step = first.cadenceUs ?: return null
        if (!AvcCadence.valid(step) || first.count !in 2..AvcCadence.MAX_GROUP ||
            first.start < 0 || first.end <= first.start || kotlin.math.abs(first.end - first.start - step * first.count) > first.count / 2 ||
            ((step == 20_000L || step == 40_000L) && first.end - first.start != step * first.count) ||
            spans.any { it.start != first.start || it.end != first.end || it.count != first.count ||
                it.cadenceUs != step || it.width !in 2..1920 || it.height !in 2..1080 ||
                it.width % 2 != 0 || it.height % 2 != 0 }) return null
        val width = spans.maxOf { it.width }
        val height = spans.maxOf { it.height }
        val pixels = width.toLong() * height
        val textures = spans.sumOf { it.width.toLong() * it.height * 3 / 2 }
        // Keep one complete row for a reordered tail crossing the next IDR.
        val pictures = textures * (first.count + 1)
        // The observed media rate sizes a bounded transfer allowance. A burst
        // above this allocation declines the attempt instead of growing the heap.
        // TS carries parameter sets in-band. It never allocates a separate
        // EXT-X-MAP per lane. Keep the same peak-rate and media byte caps.
        val input = inputAllowance(bitrates, secondsUs, embeddedInit = usesTransportStream)
        // Java owns the staging area and both input windows. The Rust packet
        // builder and serialized output are native allocations in the OS budget.
        val staging = app.grandvisor.tiled.AvcArchiveSamples.stagingBytes(spans.size).toLong()
        // A transport cursor keeps one demultiplexed copy of its compressed
        // input window. The lookahead holds the other network window only.
        val heap = (if (usesTransportStream) 3 else 2) * input + staging
        // Decoded planes are explicitly unmapped after worker retirement.
        // Budget the mapped bytes and one page of slack per possible image.
        val mappingSlack = spans.size * (first.count + 1) * (16L * 1024)
        val surfacePixels = outputWidth.toLong() * outputHeight
        if (surfacePixels > Int.MAX_VALUE) return null
        val total = heap + pictures + mappingSlack + 3L * surfacePixels * 4 + textures + 16L * pixels * 3 / 2 + 3L * input + 3L * staging
        val fps = kotlin.math.ceil(1_000_000.0 / step * spans.size * maxOf(1f, speed))
        if (fps > Int.MAX_VALUE) return null
        // Android reports AVC throughput at one configured size. For
        // mixed views, compare the total macroblocks with that size's rate.
        fun blocks(w: Int, h: Int) = ((w + 15L) / 16) * ((h + 15L) / 16)
        val groupBlocks = spans.sumOf { blocks(it.width, it.height) }
        val codecRate = kotlin.math.ceil(groupBlocks.toDouble() * fps / spans.size / blocks(width, height)).toInt()
        return Cost(width, height, fps.toInt(), pictures, input, heap, total, codecRate)
    }

    fun canInspectInput(bytes: Long, memory: NativeStitchingDeviceBudget.Headroom): Boolean =
        bytes > 0L && !memory.lowMemory && bytes <= memory.jvmHeadroom / 4 &&
            (!memory.lowRam || bytes <= NativeStitchingDeviceBudget.fragmentHeadroom(memory))

    /** Each lane needs its current parent and an independent successor.
     * Keep both full transfer allowances. The third allowance is workspace
     * for transient raw/demux overlap, bounded again at every reader call.
     * The decoder and full picture queue still pass the separate fits check. */
    fun phasedInputBudget(input: Long, staging: Long, memory: NativeStitchingDeviceBudget.Headroom): Long? {
        if (input !in 1L..Long.MAX_VALUE / 3 || staging <= 0L || memory.jvmHeadroom <= 0L ||
            memory.lowMemory || memory.threshold < 0 || memory.available <= memory.threshold) return null
        val limit = minOf(memory.jvmHeadroom / 4, NativeStitchingDeviceBudget.fragmentHeadroom(memory))
        if (staging >= limit) return null
        val bytes = minOf(input * 3, limit - staging)
        return bytes.takeIf { it >= input * 2 && canInspectInput(it + staging, memory) }
    }

    fun fits(cost: Cost, memory: NativeStitchingDeviceBudget.Headroom): Boolean {
        if (memory.lowMemory || memory.threshold < 0 || memory.available <= memory.threshold) return false
        val osBudget = if (memory.lowRam) NativeStitchingDeviceBudget.fragmentHeadroom(memory)
            else (memory.available - memory.threshold) / 2
        val jvmBudget = memory.jvmHeadroom / if (memory.lowRam) 4 else 2
        return cost.heap <= jvmBudget && cost.total <= osBudget
    }

    data class ExpansionBudget(val cost: Cost, val maxCameras: Int, val additionalRate: Int,
                               val canReplace: Boolean = false)

    // A late optional read can overlap both normal input windows.
    // Count that allocation once against each independent limit.
    private fun Cost.withOverlap() = copy(heap = heap + input, total = total + input)

    /** Called once on the admission worker. Reuse its memory snapshot and
     * pin any optional expansion to the already selected decoder. */
    internal fun reserveExpansion(
        base: Cost, cameraCount: Int, maxGroup: Int, cadenceUs: Long, durationUs: Long,
        existingRates: List<Int>, outputWidth: Int, outputHeight: Int, speed: Float,
        memory: NativeStitchingDeviceBudget.Headroom, codec: String,
        existingSizes: List<AvcRenditions.Size>? = null,
    ): ExpansionBudget {
        val capabilities by lazy(LazyThreadSafetyMode.NONE) {
            runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .firstOrNull { it.name == codec }?.let(::hardwareCapabilities)
            }.getOrNull()
        }
        return reserveExpansion(base, cameraCount, maxGroup, cadenceUs, durationUs, existingRates,
            outputWidth, outputHeight, speed, memory, existingSizes) { candidate ->
            capabilities?.let { supports(it, candidate) } == true
        }
    }

    internal fun reserveExpansion(
        base: Cost, cameraCount: Int, maxGroup: Int, cadenceUs: Long, durationUs: Long,
        existingRates: List<Int>, outputWidth: Int, outputHeight: Int, speed: Float,
        memory: NativeStitchingDeviceBudget.Headroom, existingSizes: List<AvcRenditions.Size>? = null,
        supportsRate: (Cost) -> Boolean,
    ): ExpansionBudget {
        val unchanged = ExpansionBudget(base, cameraCount, 0)
        if (cameraCount !in 2..MAX_AVC_FEEDS || existingRates.size != cameraCount || existingRates.any { it <= 0 } ||
            durationUs <= 0 || outputWidth <= 0 || outputHeight <= 0 || !speed.isFinite() || speed <= 0 ||
            maxGroup !in 2..AvcCadence.MAX_GROUP || !AvcCadence.valid(cadenceUs)) return unchanged
        if (memory.lowRam) {
            val replacement = base.withOverlap()
            return if (fits(replacement, memory)) ExpansionBudget(replacement, cameraCount, 0, canReplace = true)
                else unchanged
        }
        val rate = existingRates.max()
        // New lanes can use the entire decoder envelope. Existing lanes
        // remain subject to the original per-camera dimensions and bitrates.
        val span = AvcSampleWindow.Span(0, cadenceUs * maxGroup, maxGroup,
            base.width, base.height, cadenceUs, false)
        val retained = if (existingSizes == null) List(cameraCount) { span }
            else {
                if (existingSizes.size != cameraCount || existingSizes.indices.any {
                        val size = existingSizes[it]
                        size.width !in 2..base.width || size.height !in 2..base.height || size.rate != existingRates[it]
                    }) return unchanged
                existingSizes.map { span.copy(width = it.width, height = it.height) }
            }
        // Keep the small-grid reserve bounded. Larger selections can add
        // one lane in place without reserving a full grid for every session.
        val reserveLimit = minOf(MAX_AVC_FEEDS, maxOf(8, cameraCount + 1))
        for (count in reserveLimit downTo cameraCount + 1) {
            val rates = existingRates + List(count - cameraCount) { rate }
            val expanded = cost(retained + List(count - cameraCount) { span }, durationUs, rates,
                outputWidth, outputHeight, speed)?.withOverlap() ?: continue
            if (fits(expanded, memory) && supportsRate(expanded))
                return ExpansionBudget(expanded, count, rate, canReplace = true)
        }
        // Replacing a freed lane within its original limits uses the already
        // admitted decoder rate, even at capacity. Only the read overlaps.
        val replacement = base.withOverlap()
        return if (fits(replacement, memory)) ExpansionBudget(replacement, cameraCount, 0, canReplace = true)
            else unchanged
    }

    private fun hardwareCapabilities(info: android.media.MediaCodecInfo): CodecCapabilities? {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        if (info.isEncoder || !info.isHardwareAccelerated || mime !in info.supportedTypes) return null
        return runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
    }

    private fun supports(caps: CodecCapabilities, cost: Cost): Boolean = runCatching {
        val video = requireNotNull(caps.videoCapabilities)
        caps.isFeatureSupported(CodecCapabilities.FEATURE_AdaptivePlayback) &&
            !caps.isFeatureRequired(CodecCapabilities.FEATURE_SecurePlayback) &&
            CodecCapabilities.COLOR_FormatYUV420Flexible in caps.colorFormats &&
            video.areSizeAndRateSupported(cost.width, cost.height, cost.codecRate.toDouble()) &&
            (video.getAchievableFrameRatesFor(cost.width, cost.height)?.upper?.let {
                it >= cost.codecRate
            } ?: video.supportedPerformancePoints?.any {
                it.covers(android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint(
                    cost.width, cost.height, cost.codecRate))
            } == true)
    }.getOrDefault(false)

    fun hardwareSelection(): (Cost) -> String? {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.mapNotNull { info ->
            hardwareCapabilities(info)?.let { info.name to it }
        }
        return { cost -> candidates.firstOrNull { (_, caps) -> supports(caps, cost) }?.first }
    }
}
