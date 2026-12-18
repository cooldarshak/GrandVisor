package app.grandvisor.tiled

/** Necessary area bound for non-overlapping, axis-aligned, non-rotated full
 * coded source rectangles. Not a packing, HEVC partition or codec admission.
 *
 * For any feasible placement, choose one separating axis for every pair.
 * Along each axis the resulting separation constraints form a DAG (positive
 * rectangle lengths). Longest-path coordinates preserve every chosen
 * separation and do not exceed the original bounding dimensions. They are
 * multiples of the GCD of lengths on that axis. Therefore a lattice-sized
 * bounding rectangle no larger in either dimension must exist. Its area is
 * at least the sum of source areas. Minimizing that necessary area across
 * the bounded lattice cannot overestimate the true packing optimum.
 */
internal object HevcRectangleAreaBound {
    fun minimum(widths: IntArray, heights: IntArray, maxWidth: Int, maxHeight: Int): Long? {
        if (widths.size !in 1..24 || heights.size != widths.size ||
            maxWidth !in 1..65535 || maxHeight !in 1..65535 ||
            widths.any { it !in 1..maxWidth } || heights.any { it !in 1..maxHeight }) return null
        fun gcd(a: Int, b: Int): Int {
            var x = a; var y = b
            while (y != 0) { val r = x % y; x = y; y = r }
            return x
        }
        fun ceilDiv(n: Long, d: Long): Long = n / d + if (n % d == 0L) 0 else 1
        val unitWidth = widths.reduce(::gcd)
        val unitHeight = heights.reduce(::gcd)
        val widest = widths.maxOrNull()!! / unitWidth
        val tallest = heights.maxOrNull()!! / unitHeight
        val maxColumns = maxWidth / unitWidth
        val maxRows = maxHeight / unitHeight
        val unitArea = unitWidth.toLong() * unitHeight
        val uniqueUnits = widths.indices.sumOf { i ->
            (widths[i] / unitWidth).toLong() * (heights[i] / unitHeight)
        }
        var best = Long.MAX_VALUE
        for (columns in widest..maxColumns) {
            val rows = maxOf(tallest.toLong(), ceilDiv(uniqueUnits, columns.toLong()))
            if (rows <= maxRows) best = minOf(best, columns.toLong() * rows)
        }
        return if (best == Long.MAX_VALUE) null else best * unitArea
    }
}
