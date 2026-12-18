package app.grandvisor.tiled

/** Exhaustive pixel-position oracle, independent of the GCD bound. */
private fun exact(rectangles: List<Pair<Int, Int>>, maxW: Int, maxH: Int): Long? {
    val sorted = rectangles.sortedByDescending { it.first * it.second }
    fun fits(w: Int, h: Int): Boolean {
        fun place(i: Int, occupied: Long): Boolean {
            if (i == sorted.size) return true
            val (rw, rh) = sorted[i]
            for (y in 0..h-rh) for (x in 0..w-rw) {
                var mask = 0L
                for (dy in 0 until rh) for (dx in 0 until rw)
                    mask = mask or (1L shl ((y+dy)*w+x+dx))
                if (mask and occupied == 0L && place(i+1, occupied or mask)) return true
            }
            return false
        }
        return place(0, 0L)
    }
    val area = sorted.sumOf { it.first * it.second }
    return (1..maxW).flatMap { w -> (1..maxH).map { h -> w to h } }
        .filter { (w,h) -> w*h >= area && sorted.all { (rw,rh) -> rw<=w && rh<=h } }
        .sortedBy { (w,h) -> w*h }
        .firstOrNull { (w,h) -> fits(w,h) }?.let { (w,h) -> (w*h).toLong() }
}

fun main() {
    var cases = 0; var feasible = 0; var exactBounds = 0
    val options = listOf(1 to 1, 1 to 2, 2 to 1, 2 to 2, 2 to 4, 4 to 2, 3 to 3, 4 to 4)
    for (i in options.indices) for (j in i..options.lastIndex) for (k in j..options.lastIndex) {
        val rs = listOf(options[i], options[j], options[k])
        for (w in 2..6) for (h in 2..6) {
            val optimum = exact(rs, w, h)
            val bound = HevcRectangleAreaBound.minimum(rs.map { it.first }.toIntArray(),
                rs.map { it.second }.toIntArray(), w, h)
            if (optimum != null) {
                feasible++
                check(bound != null && bound <= optimum) { "overbound $rs $w x $h bound=$bound actual=$optimum" }
                if (bound == optimum) exactBounds++
            }
            cases++
        }
    }
    fun real(big: Int, small: Int, expected: Long) {
        val w = IntArray(big+small) { if (it < big) 1920 else 960 }
        val h = IntArray(big+small) { if (it < big) 1088 else 544 }
        check(HevcRectangleAreaBound.minimum(w, h, 4096, 2176) == expected)
    }
    real(1,3,4177920L); real(1,5,4700160L); real(2,6,8355840L); real(1,7,6266880L)
    check(HevcRectangleAreaBound.minimum(intArrayOf(65535), intArrayOf(65535),65535,65535)==4294836225L)
    check(HevcRectangleAreaBound.minimum(intArrayOf(0),intArrayOf(4),6,6)==null)
    check(HevcRectangleAreaBound.minimum(intArrayOf(4),intArrayOf(),6,6)==null)
    check(HevcRectangleAreaBound.minimum(intArrayOf(4,4,4),intArrayOf(4,4,4),6,6)==null)
    check(HevcRectangleAreaBound.minimum(intArrayOf(1),intArrayOf(1),Int.MAX_VALUE,6)==null)
    println("PASS: $cases independent exhaustive pixel-position cases; feasible=$feasible exact_bounds=$exactBounds; four actual/synthetic geometry profiles and five boundary cases")
}
