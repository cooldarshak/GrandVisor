package app.grandvisor

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import app.grandvisor.tiled.NativeStitchingDeviceBudget

/** One bounded clear replay admission, independent of season, channel or phone model. */
internal object AvcPlaybackAdmission {
    data class Cost(val width: Int, val height: Int, val fps: Int, val pictures: Long,
                    val input: Long, val heap: Long, val total: Long, val codecRate: Int)

    fun inputAllowance(bitrates: List<Int>, secondsUs: Long): Long {
        require(bitrates.size in 2..8 && bitrates.all { it > 0 } && secondsUs > 0)
        return bitrates.sumOf {
            val estimate = (it * (secondsUs / 8_000_000.0) * 2).toLong()
            minOf(estimate, app.grandvisor.tiled.F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong()) +
                app.grandvisor.tiled.F1HlsFeedCapture.MAX_INIT_BYTES
        }
    }

    fun cost(spans: List<AvcSampleWindow.Span>, secondsUs: Long, bitrates: List<Int>,
             outputWidth: Int, outputHeight: Int, speed: Float = 1f): Cost? {
        if (!speed.isFinite() || speed <= 0f) return null
        if (spans.size !in 2..8 || spans.size != bitrates.size || bitrates.any { it <= 0 } ||
            secondsUs <= 0 || outputWidth <= 0 || outputHeight <= 0) return null
        val first = spans.first()
        val step = first.cadenceUs ?: return null
        if (step !in listOf(20_000L, 40_000L) || first.count !in 2..100 ||
            first.start < 0 || first.end <= first.start || first.end - first.start != step * first.count ||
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
        val input = inputAllowance(bitrates, secondsUs)
        // Java owns the staging area and both input windows. The Rust packet
        // builder and serialized output are native allocations in the OS budget.
        val staging = app.grandvisor.tiled.AvcArchiveSamples.stagingBytes(spans.size).toLong()
        val heap = 2 * input + staging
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

    fun fits(cost: Cost, memory: NativeStitchingDeviceBudget.Headroom): Boolean =
        !memory.lowRam && !memory.lowMemory && memory.threshold >= 0 &&
            memory.available > memory.threshold && cost.heap <= memory.jvmHeadroom / 2 &&
            cost.total <= (memory.available - memory.threshold) / 2

    fun hardware(cost: Cost): String? {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            !info.isEncoder && info.isHardwareAccelerated && mime in info.supportedTypes && runCatching {
                val caps = info.getCapabilitiesForType(mime)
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
        }?.name
    }
}
