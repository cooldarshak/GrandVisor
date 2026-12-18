package app.grandvisor

/** Bounded presentation geometry, independent of the playback/decoder lifecycle. */
internal object AdaptiveFeedResize {
    private fun contains(a: Area, s: Slot) = s.x >= a.x - 0.01f && s.y >= a.y - 0.01f &&
        s.x + s.w <= a.x + a.w + 0.01f && s.y + s.h <= a.y + a.h + 0.01f
    private fun intersects(a: Area, b: Area) = a.x < b.x + b.w - 0.01f &&
        b.x < a.x + a.w - 0.01f && a.y < b.y + b.h - 0.01f && b.y < a.y + a.h - 0.01f

    private fun subtract(a: Area, cut: Area, horizontal: Boolean): List<Area> {
        if (!intersects(a, cut)) return listOf(a)
        val l = maxOf(a.x, cut.x); val r = minOf(a.x + a.w, cut.x + cut.w)
        val t = maxOf(a.y, cut.y); val b = minOf(a.y + a.h, cut.y + cut.h)
        return (if (horizontal) listOf(
            Area(a.x, a.y, a.w, t - a.y), Area(a.x, b, a.w, a.y + a.h - b),
            Area(a.x, t, l - a.x, b - t), Area(r, t, a.x + a.w - r, b - t)
        ) else listOf(
            Area(a.x, a.y, l - a.x, a.h), Area(r, a.y, a.x + a.w - r, a.h),
            Area(l, a.y, r - l, t - a.y), Area(l, b, r - l, a.y + a.h - b)
        )).filter { it.w > 0.01f && it.h > 0.01f }
    }
    private data class Fit(val cols: Int, val w: Float)
    private fun fit(a: Area, n: Int, cap: Float): Fit {
        var best = Fit(1, 0f)
        for (cols in 1..n) {
            val rows = (n + cols - 1) / cols
            val w = minOf(a.w / cols, a.h / rows * 16f / 9f, cap)
            if (w > best.w) best = Fit(cols, w)
        }
        return best
    }
    private fun slots(a: Area, n: Int, f: Fit): List<Slot> {
        val rows = (n + f.cols - 1) / f.cols
        val h = f.w * 9f / 16f
        val y = a.y + (a.h - rows * h) / 2
        return List(n) { i ->
            val count = minOf(f.cols, n - i / f.cols * f.cols)
            Slot(a.x + (a.w - count * f.w) / 2 + i % f.cols * f.w,
                y + i / f.cols * h, f.w)
        }
    }
    /** Anchor first; if anchor is an onboard, main second. Null retains last legal geometry. */
    fun solve(area: Area, anchor: Slot, count: Int, anchorIsMain: Boolean,
              obstacles: List<Area>, minimumWidth: Float): List<Slot>? {
        if (count !in 1..AppState.MAX_SINGLE_DECODER_FEEDS || !anchor.w.isFinite() ||
            anchor.w < 1f || !contains(area, anchor) ||
            !minimumWidth.isFinite() || area.w < 1f || area.h < 1f) return null
        val anchorArea = Area(anchor.x, anchor.y, anchor.w, anchor.h)
        if (obstacles.any { intersects(it, anchorArea) }) return null
        if (count == 1) return listOf(anchor)
        val requestedMinimum = minimumWidth.coerceAtLeast(1f)
        if (anchor.w < requestedMinimum) return null
        val n = count - 1
        val cap = if (anchorIsMain) anchor.w * 0.99f else Float.MAX_VALUE
        val minWidth = minOf(requestedMinimum, cap).coerceAtLeast(1f)
        var best: List<Slot>? = null
        var scoreBest = -1.0
        for (horizontal in listOf(true, false)) {
            var regions = subtract(area, anchorArea, horizontal)
            for (obstacle in obstacles) regions = regions.flatMap { subtract(it, obstacle, horizontal) }
            regions = regions.filter { minOf(it.w, it.h * 16f / 9f) >= minWidth }
            if (regions.isEmpty()) continue
            val fits = Array(regions.size) { r -> Array(n + 1) { k -> fit(regions[r], k, cap) } }
            // One DP pass tracks whether a region can supply a main tile larger than
            // the onboard anchor. No repeated solve per region, even with 24 feeds.
            val stride = (n + 1) * 2
            val dp = Array(regions.size + 1) { DoubleArray(stride) { -1.0 } }
            val choice = Array(regions.size + 1) { IntArray(stride) { -1 } }
            val priorFlag = Array(regions.size + 1) { IntArray(stride) { -1 } }
            dp[0][if (anchorIsMain) 1 else 0] = 0.0
            for (r in regions.indices) for (used in 0..n) for (flag in 0..1) {
                val prior = dp[r][used * 2 + flag]
                if (prior < 0) continue
                for (k in 0..n - used) {
                    val w = fits[r][k].w
                    if (k > 0 && w < minWidth) continue
                    val nextFlag = if (flag == 1 || k > 0 && w > anchor.w + 0.01f) 1 else 0
                    val index = (used + k) * 2 + nextFlag
                    val score = prior + k * w.toDouble() * w
                    if (score > dp[r + 1][index]) {
                        dp[r + 1][index] = score
                        choice[r + 1][index] = k
                        priorFlag[r + 1][index] = flag
                    }
                }
            }
            if (dp[regions.size][n * 2 + 1] < 0) continue
            var used = n
            var flag = 1
            val packed = ArrayList<Slot>(n)
            for (r in regions.indices.reversed()) {
                val index = used * 2 + flag
                val k = choice[r + 1][index]
                if (k < 0) break
                if (k > 0) packed.addAll(slots(regions[r], k, fits[r][k]))
                flag = priorFlag[r + 1][index]
                used -= k
            }
            if (used != 0 || packed.size != n) continue
            packed.sortByDescending { it.w }
            if (!anchorIsMain) {
                val main = packed.first()
                if (main.w <= anchor.w + 0.01f) continue
                for (i in 1 until packed.size) {
                    val slot = packed[i]
                    if (slot.w >= main.w) {
                        val w = (main.w * 0.99f).coerceAtLeast(minWidth)
                        if (w >= main.w) continue
                        packed[i] = Slot(slot.x + (slot.w - w) / 2,
                            slot.y + (slot.h - w * 9f / 16f) / 2, w)
                    }
                }
                if (packed.drop(1).any { it.w >= main.w }) continue
            }
            val candidate = listOf(anchor) + packed
            val score = candidate.sumOf { it.w.toDouble() * it.w } +
                packed.minOf { it.w }.let { it.toDouble() * it * n * 0.15 }
            if (score > scoreBest) { scoreBest = score; best = candidate }
        }
        return best
    }
}
