package app.grandvisor

/** Next on-track neighbour, indexed by original row order. Equal fractions are
 * neighbours with zero gap. Preserve the exhaustive rule for unusual inputs. */
internal fun pitAheadGaps(fractions: List<Float>): List<Float?> {
    if (fractions.size < 2) return List(fractions.size) { null }
    if (fractions.any { !it.isFinite() || it < 0f || it >= 1f || it.toRawBits() == Int.MIN_VALUE }) {
        return fractions.mapIndexed { i, at ->
            fractions.indices.filter { it != i }.minOfOrNull { (fractions[it] - at).mod(1f) }
        }
    }
    val order = fractions.indices.sortedBy { fractions[it] }
    val gaps = arrayOfNulls<Float>(fractions.size)
    var first = 0
    while (first < order.size) {
        val at = fractions[order[first]]
        var end = first + 1
        while (end < order.size && fractions[order[end]] == at) end++
        val gap = if (end - first > 1) 0f else
            (fractions[order[end % order.size]] - at).mod(1f)
        for (i in first until end) gaps[order[i]] = gap
        first = end
    }
    return gaps.asList()
}
