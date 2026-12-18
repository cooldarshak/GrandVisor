package app.grandvisor

/** Each role receives its own continuous, data-ready proof window. */
internal class PlanJFirstDrawWatchdog(private val timeoutMs:Long=15_000L){
    private val since=HashMap<String,Long>()
    fun reset(role:String){since.remove(role)}
    fun clear(){since.clear()}
    fun check(missing:Set<String>,ready:Set<String>,now:Long):String?{
        since.keys.retainAll(missing.intersect(ready))
        for(role in missing){
            if(role !in ready)continue
            val start=since.getOrPut(role){now}
            if(now-start>=timeoutMs)return role
        }
        return null
    }
}
