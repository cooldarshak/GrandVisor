package app.grandvisor

import app.grandvisor.tiled.HevcArchiveAtlasPlan

/** Keep Media3's initial allocation as the minimum. Query aligned multiples of
 * the current coded picture and the hardware maximum within the atlas budget.
 * Probe only at configuration time. Each candidate must pass the rate check. */
internal object AdaptiveCodecEnvelope {
    // Media3 rejects a display-size change when HEVC reports the same coded
    // size on both formats. Check the proved SPS geometry before queue claim.
    fun permitsHevcCropTransition(activeDisplay: Pair<Int, Int>, activeCoded: Pair<Int, Int>,
                                  nextDisplay: Pair<Int, Int>, nextCoded: Pair<Int, Int>): Boolean =
        activeCoded != nextCoded || activeDisplay == nextDisplay

    // Media3 can omit the frame rate on a sideloaded DASH representation.
    // The prepared archive knows it from the track timescale and sample duration.
    fun playbackRate(streamRates: Sequence<Float>, archiveRate: Double?): Double? {
        val declared = streamRates.filter { it.isFinite() && it > 0 }.maxOrNull()?.toDouble()
        val measured = archiveRate?.takeIf { it.isFinite() && it > 0 }
        return maxOf(declared ?: 0.0, measured ?: 0.0).takeIf { it > 0 }
    }

    fun choose(width: Int, height: Int, maxWidth: Int, widthAlignment: Int, heightAlignment: Int,
               maxHeightAt: (Int) -> Int, supported: (Int, Int) -> Boolean): Pair<Int, Int>? {
        val limit = minOf(maxWidth, HevcArchiveAtlasPlan.MAX_CODED_WIDTH)
        if (width !in 1..limit || height !in 1..HevcArchiveAtlasPlan.MAX_CODED_HEIGHT ||
            widthAlignment !in 1..limit || heightAlignment !in 1..HevcArchiveAtlasPlan.MAX_CODED_HEIGHT) return null
        fun candidates(base: Int, bound: Int, alignment: Int): List<Int> {
            if (bound < base) return emptyList()
            val max = bound / alignment * alignment
            return (listOf(max) + (minOf(max / base, 8) downTo 1).map {
                (it * base + alignment - 1) / alignment * alignment
            }).distinct().filter { it in base..max }
        }
        var best: Pair<Int, Int>? = null
        var area = 0
        for (w in candidates(width, limit, widthAlignment)) {
            val high = runCatching { maxHeightAt(w) }.getOrNull() ?: continue
            for (h in candidates(height, minOf(high, HevcArchiveAtlasPlan.MAX_CODED_HEIGHT), heightAlignment)) {
                if (w * h <= area) break
                if (runCatching { supported(w, h) }.getOrDefault(false)) {
                    best = w to h
                    area = w * h
                    break
                }
            }
        }
        return best
    }
}
