package app.grandvisor

/** The actual replay matrix. An unavailable count remains a reported cell. */
internal object PlanRScenarioSchedule {
    data class Overlay(val id:String,val map:Boolean,val tower:Boolean)
    data class Cell(val count:Int,val overlay:Overlay) {
        val id:String get()="${overlay.id}_${count}"
    }
    val counts=listOf(1,4,8)
    /** Euler circuit through every supported ordered count pair exactly once.
     * Begin and end with the original audible feed; no extra reset between edges. */
    fun transitionCounts(maximum: Int): List<Int> {
        require(maximum in 1..8)
        val pending = (0..maximum).map { from ->
            (1..maximum).filter { it != from }.toMutableList()
        }
        val stack = mutableListOf(1)
        val reversed = mutableListOf<Int>()
        while (stack.isNotEmpty()) {
            val edges = pending[stack.last()]
            if (edges.isEmpty()) reversed.add(stack.removeAt(stack.lastIndex))
            else stack.add(edges.removeAt(0))
        }
        return reversed.asReversed()
    }
    val overlays=listOf(Overlay("MAP_TOWER",true,true),Overlay("MAP_ONLY",true,false),
        Overlay("TOWER_ONLY",false,true),Overlay("NO_OVERLAYS",false,false))
    val cells=overlays.flatMap{overlay->counts.map{count->Cell(count,overlay)}}
}
