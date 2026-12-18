package app.grandvisor

/** Per-sampler cache; the caller must retain the same immutable history owners. */
internal class OverlayRetiredSnapshotCache(size: Int) {
    @PublishedApi internal val indices = IntArray(size) { Int.MIN_VALUE }
    @PublishedApi internal val values = BooleanArray(size)

    inline fun read(slot: Int, index: Int, lookup: (Int) -> Boolean): Boolean {
        if (indices[slot] != index) {
            values[slot] = lookup(index)
            indices[slot] = index
        }
        return values[slot]
    }
}
