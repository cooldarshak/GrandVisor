package app.grandvisor

import androidx.compose.runtime.compositionLocalOf

/** The hosted composition alone can satisfy readiness. The inline startup
 * painter cannot falsely qualify an empty embedded frame. One bounded bit
 * mask per host epoch, changed only on the UI drawing thread. */
internal class PlanJHostedDrawProof(roles:Set<String>){
    private val required=(if("map" in roles)1 else 0) or (if("tower" in roles)2 else 0)
    private var observed=0
    fun drawn(role:String){observed=observed or when(role){"map"->1;"tower"->2;else->0}}
    fun reset(){observed=0}
    val ready get()=(observed and required)==required
}
internal val LocalPlanJHostedDrawProof=compositionLocalOf<PlanJHostedDrawProof?>{null}
