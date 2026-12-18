package app.grandvisor

/** Pure evidence policy: lifecycle revisions invalidate the whole window,
 * and elapsed-vs-uptime divergence reveals suspend. Unknown stays unknown. */
internal object PlanAForegroundFence {
    data class Edge(val resumed:Boolean?,val revision:Long,val elapsedMs:Long,val uptimeMs:Long)
    fun verdict(start:Edge,end:Edge):String {
        if(start.resumed!=true || end.resumed!=true)return "FOREGROUND_UNKNOWN_OR_INACTIVE"
        if(start.revision!=end.revision)return "LIFECYCLE_CHANGED"
        val elapsed=end.elapsedMs-start.elapsedMs;val uptime=end.uptimeMs-start.uptimeMs
        if(elapsed<0 || uptime<0)return "CLOCK_UNKNOWN"
        if(elapsed-uptime>20)return "SUSPEND_OBSERVED"
        return "NO_FOREGROUND_TRANSITION_OBSERVED"
    }
}
