package app.grandvisor

/**
 * Image prefetch should never scale with the total size of the F1 home
 * catalogue. Keep only the currently settled carousel slide and its nearest
 * neighbours warm at thumbnail resolution. Full-resolution loading belongs
 * to the actual visible AsyncImage.
 */
internal fun carouselPrefetchIndices(settledPage: Int, count: Int): List<Int> {
    if (count <= 0) return emptyList()
    return listOf(0L, 1L, -1L)
        .map { delta -> Math.floorMod(settledPage.toLong() + delta, count.toLong()).toInt() }
        .distinct()
}

/** Only the sole visible artwork when the pager has one item. For a genuine
 * carousel preserve both adjacent painters and existing prefetch behavior.
 * The actual endless pager is bounded; guard the integer edge independently. */
internal fun carouselArtworkPages(base: Int, count: Int): IntRange =
    when {
        count <= 0 -> IntRange.EMPTY
        count == 1 -> 0..0
        else -> base..(base.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
