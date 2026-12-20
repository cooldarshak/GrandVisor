package app.grandvisor.scene

/** Give a pending decoder image a chance to retire the old sampling fence.
 * Both worker and local renderer call this under SceneLatchAccess.
 * Never skips a GPU dependency, never releases an in-use image. */
internal class SceneFenceDrainPolicy {
    private var pendingSinceNs=0L
    private var retries=0
    val draining:Boolean get()=pendingSinceNs!=0L
    fun onFencePending(nowNs:Long, clearWorker:Boolean=false):Long{
        val first = !draining
        if(!draining){pendingSinceNs=nowNs.coerceAtLeast(1L);retries=0}
        // Yield to already enqueued work, then poll this same fence once
        // before paying the 1–4 ms timer penalty. No busy wait and no GL
        // access unless the worker actually sees a signalled fence.
        if (first && clearWorker) return 0L
        val delay=when(retries){0,1->1L;2,3->2L;else->4L}
        retries=(retries+1).coerceAtMost(4)
        return delay
    }
    fun localMaySample():Boolean=!draining
    fun complete():Long{
        val start=pendingSinceNs
        pendingSinceNs=0L;retries=0
        return start
    }
}
