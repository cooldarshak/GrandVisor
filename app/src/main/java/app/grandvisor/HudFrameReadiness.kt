package app.grandvisor

/** Bounded waiting for actual layout/capture readiness. No empty frame may
 * replace a valid picture while a source is being registered or resized. */
internal class HudFrameReadiness(private val initialTimeoutMs:Long=2_000L,
    private val replacementTimeoutMs:Long=500L) {
    private var readyOnce=false
    private var missingSince:Long?=null
    fun reset(){readyOnce=false;missingSince=null}
    fun observe(ready:Boolean,nowMs:Long):Boolean {
        if(ready){readyOnce=true;missingSince=null;return true}
        val start=missingSince?:nowMs.also{missingSince=it}
        check(nowMs-start < (if(readyOnce)replacementTimeoutMs else initialTimeoutMs)) {
            "HUD frame never became ready"
        }
        return false
    }
}
