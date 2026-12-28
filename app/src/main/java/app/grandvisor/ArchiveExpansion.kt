package app.grandvisor

/**
 * The ordered camera capture stays immutable while the visible subset changes.
 * This covers silent removals during an expansion and during a background
 * retirement that still contains every visible feed. Playback looper only.
 */
internal class ArchiveExpansion<T:Any>(
    private val ordered:List<Pair<Int,T>>,
    private val incumbent:Set<Int>,
    private val programme:Int,
    retiring: Boolean = false,
) {
    private val hidden = mutableSetOf<Int>()
    val changed get() = hidden.isNotEmpty()
    private val eligible = ordered.size in 2..app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS &&
        (if (retiring) incumbent.size == ordered.size else incumbent.size in 2 until ordered.size) &&
        programme in incumbent && ordered.map { it.first }.toSet().let { it.size==ordered.size && it.containsAll(incumbent) }

    fun matches(current:List<Pair<Int,T>>):Boolean {
        if (current.size != ordered.size-hidden.size) return false
        var index=0
        for ((id,owner) in ordered) {
            if (id in hidden) continue
            val tile = current[index++]
            if (id!=tile.first || owner!==tile.second) return false
        }
        return true
    }

    /** No exchange, no newly added source removal, no audio transfer. Those
     * require new admission and must supersede the old capture as usual. */
    fun hide(current:List<Pair<Int,T>>, requested:List<Int>, handoff:Any? = null):Boolean {
        if (!eligible || !matches(current) || requested.isEmpty() ||
            requested.distinct().size!=requested.size || requested.any {
                it==programme || it !in incumbent || it in hidden
            }) return false
        // The decoder may already own this transfer. Change its staged
        // visibility first, so a stale or detached surface cannot leave the
        // UI claiming a removal that the renderer did not accept.
        val active = stage
        if (active != null || handoff != null) {
            if (active == null || active.handoff !== handoff || !active.reduce(hidden + requested)) return false
        }
        hidden.addAll(requested)
        return true
    }

    private class Stage(val handoff:Any, val reduce:(Set<Int>)->Boolean)
    private var stage:Stage? = null

    fun staged(handoff:Any, reduce:(Set<Int>)->Boolean) {
        check(stage==null)
        stage=Stage(handoff,reduce)
    }

    fun endStage(handoff:Any) {
        if (stage?.handoff === handoff) stage=null
    }

    fun isHidden(id:Int) = id in hidden
    fun hiddenIds():Set<Int> = hidden.toSet()
}
