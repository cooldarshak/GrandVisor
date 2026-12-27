package app.grandvisor.tiled

/** Immutable record of the actual coded grid, not an estimate from display pixels. */
internal data class StandbyGrid(
    val width: Int, val height: Int, val labels: List<String>,
    val cells: List<HevcTizenGridComposer.CellSelection>, val filler: Set<Int>,
    val visible: List<HevcMixedArchiveAtlasPlan.SourceRect>,
) {
    // Every real incumbent tile must keep its destination and visible crop.
    // The previous complete picture supplies the fallback until the reader
    // accepts an independently verified cut. No fragments are patched in place.
    fun admits(next: StandbyGrid): Boolean {
        if (width != next.width || height != next.height || filler.isEmpty() ||
            next.cells.size != cells.size || next.labels.size <= labels.size ||
            next.labels.take(labels.size) != labels || next.labels.distinct().size != next.labels.size ||
            visible.size != labels.size || next.visible.size != next.labels.size ||
            next.visible.take(labels.size) != visible) return false
        val covered = mutableSetOf<Int>()
        for (i in cells.indices) {
            val from = cells[i]
            val to = next.cells[i]
            if (from.outputColumn != to.outputColumn || from.outputRow != to.outputRow) return false
            if (i !in filler) {
                if (i in next.filler || from != to) return false
            } else if (i !in next.filler) {
                if (to.feedIndex !in labels.size until next.labels.size) return false
                covered.add(to.feedIndex)
            }
        }
        return covered.size == next.labels.size - labels.size
    }
}
