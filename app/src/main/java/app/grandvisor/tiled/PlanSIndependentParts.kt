package app.grandvisor.tiled

/** Only exact, bounded, independently advertised clear HLS units can replace
 * a complete parent segment in the experimental native playback timeline.
 * The actual CMAF/RAP/native-output proof is still required on every read. */
internal object PlanSIndependentParts {
    data class Part(val startUs: Long, val durationUs: Long, val independent: Boolean,
                    val preload: Boolean, val gap: Boolean, val clearWithMap: Boolean,
                    val distinctExtent: Boolean)
    data class Unit(val startUs: Long, val durationUs: Long)
    fun plan(startUs: Long, durationUs: Long, feeds: List<List<Part>>): List<Unit>? {
        if (startUs < 0 || durationUs <= 0 || feeds.size !in 2..8) return null
        val count = feeds.first().size
        if (count !in 2..64 || feeds.any { it.size != count }) return null
        if (startUs > Long.MAX_VALUE - durationUs) return null
        val end = startUs + durationUs
        var cursor = startUs
        val result = ArrayList<Unit>(count)
        for (i in 0 until count) {
            val first = feeds[0][i]
            if (first.startUs != cursor || first.durationUs <= 0 ||
                first.durationUs > end - cursor) return null
            if (feeds.any { feed ->
                    val p = feed[i]
                    p.startUs != cursor || p.durationUs != first.durationUs ||
                        !p.independent || p.preload || p.gap || !p.clearWithMap || !p.distinctExtent
                }) return null
            result += Unit(cursor, first.durationUs)
            cursor += first.durationUs
        }
        return result.takeIf { cursor == end }
    }
}
