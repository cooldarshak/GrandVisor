package app.grandvisor

import app.grandvisor.scene.VideoWindow

/** Snapshot submitted camera identities once. There are at most a handful of
 * windows, so a bounded scan avoids allocating a composite key per tile query. */
internal class ViewerPainterProjection(windows: List<VideoWindow>?, sourceLabels: List<String>?) {
    private class Entry(val window: VideoWindow, val label: String?)
    private val entries = windows.orEmpty().map { Entry(it, sourceLabels?.getOrNull(it.source)) }

    fun window(id: Int, label: String): VideoWindow? =
        entries.firstOrNull { it.window.id == id && it.label == label }?.window

    fun index(id: Int, label: String): Int? =
        entries.indexOfFirst { it.window.id == id && it.label == label }.takeIf { it >= 0 }

    /** Return the original list on the usual already-ordered path. A missing
     * mapping inherits the requested z and slot. Ties preserve source order. */
    fun <T> painterOrder(tiles: List<T>, id: (T) -> Int, label: (T) -> String, depth: (T) -> Float): List<T> {
        if (tiles.size < 2) return tiles
        var previousZ = Float.NEGATIVE_INFINITY
        var previousSlot = -1
        for (i in tiles.indices) {
            val tile = tiles[i]
            val found = index(id(tile), label(tile))
            val z = if (found != null) entries[found].window.z else depth(tile)
            val slot = found ?: i
            val order = z.compareTo(previousZ)
            if (order < 0 || (order == 0 && slot < previousSlot)) {
                return tiles.mapIndexed { position, t ->
                    val key = index(id(t), label(t))
                    Triple(t, if (key == null) depth(t) else entries[key].window.z, key ?: position)
                }.sortedWith(compareBy<Triple<T, Float, Int>> { it.second }.thenBy { it.third })
                    .map { it.first }
            }
            previousZ = z
            previousSlot = slot
        }
        return tiles
    }
}
