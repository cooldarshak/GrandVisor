package app.grandvisor

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier

/** Independent map surface is limited to a locked, disjoint Track Map.
 * The ordinary gesture/callout painter remains the inline fallback. */
internal fun planJMapHostReason(app:AppState,controlsVisible:Boolean):String? {
    if(Build.VERSION.SDK_INT<34)return "MAP_HOST_REQUIRES_ATOMIC_SURFACE_PACKAGE"
    if(app.laptopActive||app.mapMode!=MapMode.TRACK||app.castingActive||app.externalDisplayActive||
        app.castPlaybackHandedOff||app.bakedCastSession!=null)return "MAP_HOST_ROUTE_UNAVAILABLE"
    // Locked maps still support onboard selection and pit-marker toggles.
    // HWUI hosts own the actual Compose hit targets; API34 raw hosts have
    // a public empty touch region and preserve the parent hit targets.
    if(!app.mapLocked||controlsVisible||
        app.arranging||app.chromeVisible||app.inPip||app.helpOpen||app.votePromptOpen||app.voteSheetOpen||
        app.message!=null||(app.countdownOverScreen&&app.timing?.isRace!=true)||app.replayClipRunning||
        app.mapSheetOpen||app.layoutSheetOpen||app.speedSheetOpen||app.qualitySheetOpen||
        app.captionsSheetOpen||app.tvCastingMenuOpen||app.castPickerOpen||app.picker!=null||
        app.settings.subtitles)return "MAP_HOST_INTERACTION_OR_UI"
    val map=app.activeMapPanel
    val (canvasWidth,canvasHeight)=app.canvasSize
    if(!planJPanelFits(PlanJRect(map.x,map.y,map.w,map.h),canvasWidth,canvasHeight,1920L*1080L))return "MAP_HOST_GEOMETRY"
    fun overlaps(x:Float,y:Float,w:Float,h:Float)=x<map.x+map.w && x+w>map.x && y<map.y+map.h && y+h>map.y
    if(app.tiles.any{!it.protectedCompositionHidden && overlaps(it.x,it.y,it.w,it.h)})return "MAP_HOST_VIDEO_OVERLAP"
    if(planJRadioObstacle(app)?.let{!it.valid||overlaps(it.x,it.y,it.w,it.h)}==true)return "MAP_HOST_RADIO_OVERLAP_OR_UNKNOWN_GEOMETRY"
    val tower=app.towerSpot
    if(app.towerOpen&&overlaps(tower.x,tower.y,tower.w,tower.h))return "MAP_HOST_TOWER_OVERLAP"
    return null
}
@Composable
internal fun PlanJMapHost(app:AppState,controlsVisible:Boolean,onInteractionFinished:()->Unit={},content:@Composable ()->Unit){
    val scene=LocalPlanJScene.current
    val vector=scene?.vector
    if(scene==null || vector?.mapHosted!=true || LocalPlanJCombinedHwui.current){content();return}
    // The embedded child receives normal Compose input and obeys its parent
    // stacking order. The outer map already owns the lock and gestures.
    PlanJEmbeddedHwui("map",scene,"HWUI_MAP","composition=${if(vector.panel==PlanJProfileRegistry.PanelStrategy.COMBINED)"shared_window_layers" else "embedded_panel"} painter=${vector.map.name}",onInteractionFinished=onInteractionFinished,content=content)
}
