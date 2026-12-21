package app.grandvisor

/**
 * Bounded per-row cache for native Canvas text measurement. A timing tower redraw can
 * use the same labels many times per second even when its data has not changed.
 * Typeface, size and text are all part of the key; no cached width survives a style change.
 */
internal class TowerTextWidthCache(private val capacity: Int = 96) {
    private data class Key(var text: String, var size: Float, var bold: Boolean)

    // Confined to the row or sprite painter alongside its Paint. The GL
    // worker receives immutable rasters. Never insert this probe into the LRU.
    private val probe = Key("", 0f, false)

    init { require(capacity > 0) }

    private val widths: LinkedHashMap<Key, Float> = object : LinkedHashMap<Key, Float>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Float>): Boolean {
            if (size<=capacity) return false
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_WIDTH_EVICT)
            return true
        }
    }

    // The row painter sets DEFAULT or DEFAULT_BOLD. Keep horizontal scale
    // in the identity too, since constrained labels change it before drawing.
    private val styles = LongArray(32)
    private val offsets = FloatArray(styles.size)

    inline fun baseline(size: Float, bold: Boolean, scale: Float, measure: () -> Float): Float {
        val key = (size.toRawBits().toLong() shl 32) or
            (if (bold) 1L shl 31 else 0L) or (scale.toRawBits().toLong() and 0x7fff_ffffL)
        val slot = ((key * -7046029254386353131L) ushr 59).toInt()
        if (key != 0L && styles[slot] == key) {
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_BASELINE_HIT)
            return offsets[slot]
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_BASELINE_MEASURE)
        val value = measure()
        styles[slot] = key
        offsets[slot] = value
        return value
    }

    private fun lookup(text: String, size: Float, bold: Boolean): Float? {
        probe.text = text
        probe.size = size
        probe.bold = bold
        val cached = widths[probe]
        probe.text = ""
        return cached
    }

    private fun store(text: String, size: Float, bold: Boolean, value: Float) {
        // Measurement may perform another lookup. Store the original inputs.
        widths[Key(text, size, bold)] = value
    }

    inline fun width(text: String, size: Float, bold: Boolean, measure: () -> Float): Float {
        val cached = lookup(text, size, bold)
        if (cached != null) {
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_WIDTH_HIT)
            return cached
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_WIDTH_MEASURE)
        val start = PlanA2ActivationEvidence.boundaryStart()
        val value = measure()
        if (start != 0L) PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_TEXT_MEASURE_NS, System.nanoTime()-start)
        store(text, size, bold, value)
        return value
    }

    internal fun entries(): Int = widths.size
}
