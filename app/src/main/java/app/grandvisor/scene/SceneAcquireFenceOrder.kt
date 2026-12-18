package app.grandvisor.scene

/** One render EGL context for this latch lifetime, including local/Cast
 * surfaces. The caller serializes newImage/ensureOrdered under SceneLatchAccess.
 * Mark ordered only after successful submission, never after a failed wait. */
internal class SceneAcquireFenceOrder {
    private var ordered=false
    fun newImage(){ordered=false}
    fun ensureOrdered(wait:()->Unit){
        if(ordered)return
        wait()
        ordered=true
    }
}
