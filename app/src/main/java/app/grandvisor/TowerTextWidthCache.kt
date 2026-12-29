package app.grandvisor

/**
 * Bounded cache for native Canvas text measurement. A timing tower redraw can
 * use the same labels many times per second even when its data has not changed.
 * Typeface, size and text are all part of the key; no cached width survives a style change.
 */
internal class TowerTextWidthCache(private val capacity: Int = 96) {
    init { require(capacity > 0) }

    // Drawing-thread only. Eight adjacent slots per set bound lookup and
    // replacement cost even for a long stream of changing lap and gap text.
    // No boxed floats, map nodes or key objects on the drawing path.
    private val names = arrayOfNulls<String>(capacity)
    private val variants = LongArray(capacity)
    private val widths = FloatArray(capacity)
    private val recent = LongArray(capacity)
    private val sets = (capacity - 1) / 8 + 1
    private var tick = 0L
    private var sizeUsed = 0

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

    inline fun width(text: String, size: Float, bold: Boolean, measure: () -> Float): Float {
        val variant = (size.toRawBits().toLong() shl 1) or if (bold) 1L else 0L
        val hash = text.hashCode() * 31 + variant.toInt()
        val base = (((hash xor (hash ushr 16)) and Int.MAX_VALUE) % sets) * 8
        val limit = minOf(capacity, base + 8)
        for (slot in base until limit) {
            if (names[slot] == null) break
            if (variants[slot] == variant && names[slot] == text) {
                recent[slot] = ++tick
                PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_WIDTH_HIT)
                return widths[slot]
            }
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_WIDTH_MEASURE)
        val start = PlanA2ActivationEvidence.boundaryStart()
        val value = measure()
        if (start != 0L) PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_TEXT_MEASURE_NS, System.nanoTime()-start)
        // Nested measurements may have populated the set while measuring.
        var victim = base
        for (slot in base until limit) {
            if (names[slot] == null || variants[slot] == variant && names[slot] == text) {
                victim = slot
                break
            }
            if (recent[slot] < recent[victim]) victim = slot
        }
        if (names[victim] == null) sizeUsed++
        else if (variants[victim] != variant || names[victim] != text)
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_WIDTH_EVICT)
        names[victim] = text
        variants[victim] = variant
        widths[victim] = value
        recent[victim] = ++tick
        return value
    }

    internal fun entries(): Int = sizeUsed
}
