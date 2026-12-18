package app.grandvisor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import android.os.SystemClock

internal data class PlanJMount(val selection:PlanJSelection,val transitional:Boolean=false,val attempt:Long=0L)

internal suspend fun awaitPlanJHudRetirement():Boolean {
    withFrameNanos{}
    withFrameNanos{}
    val until=SystemClock.elapsedRealtime()+3_000L
    while(HudWorkerAdmission.count()!=0 || HudRawSurfaceAdmission.count()!=0){
        if(SystemClock.elapsedRealtime()>=until)return false
        delay(25L)
    }
    return true
}

/** Retire HUD owners without touching the playback owner, Media3 surfaces or
 * media position. The transitional inline painter owns no native HUD worker.
 * If an old EGL owner cannot retire, never allocate another candidate on top.
 */
@Composable
internal fun rememberPlanJMount(settings:Settings,eligible:Boolean):PlanJMount {
    val request=settings.planJSelection
    val epoch=settings.planJRequestEpoch
    var mount by remember(settings){mutableStateOf(
        if(eligible && request.vector!=null && (HudWorkerAdmission.count()!=0 || HudRawSurfaceAdmission.count()!=0))
            PlanJMount(PlanJSelection("J-MOB-07",PlanJProfileRegistry.Vector()),true,epoch)
        else PlanJMount(request,attempt=epoch))}
    LaunchedEffect(settings,request,epoch,eligible){
        if(!eligible)return@LaunchedEffect
        if(mount.selection==request && mount.attempt==epoch && !mount.transitional)return@LaunchedEffect
        mount=PlanJMount(PlanJSelection("J-MOB-07",PlanJProfileRegistry.Vector()),true,epoch)
        if(!awaitPlanJHudRetirement()){
            settings.recordPlanJSwitchFailure(request,epoch,"HUD_OWNER_RETIREMENT_TIMEOUT")
            return@LaunchedEffect
        }
        if(settings.planJRequestEpoch==epoch && settings.planJSelection==request)
            mount=PlanJMount(request,attempt=epoch)
    }
    return mount
}
