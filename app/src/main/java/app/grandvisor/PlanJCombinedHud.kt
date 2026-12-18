package app.grandvisor

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

internal fun planJCombinedAdmission(app:AppState,vector:PlanJProfileRegistry.Vector,
    roles:Set<String>,width:Float,height:Float):PlanJCombinedGeometry? {
    if(Build.VERSION.SDK_INT<34||roles.isEmpty()||app.laptopActive||app.trackLogoAnchored||
        app.layoutMode==LayoutMode.TILE_TEST||app.arranging||app.chromeVisible||app.inPip)return null
    val panels=ArrayList<PlanJRect>(2)
    if("map" in roles){
        if(planJMapHostReason(app,false)!=null)return null
        val m=app.activeMapPanel;panels+=PlanJRect(m.x,m.y,m.w,m.h)
    }
    if("tower" in roles){
        if(planJTowerHostReason(app)!=null || (vector.combinedRaw&&app.towerOpacity!=1f))return null
        val t=app.towerSpot;panels+=PlanJRect(t.x,t.y,t.w,t.h)
    }
    val obstacles=app.tiles.filterNot{it.protectedCompositionHidden}.map{PlanJRect(it.x,it.y,it.w,it.h)}+listOfNotNull(planJRadioObstacle(app))
    return planJCombinedGeometry(panels,obstacles,width,height,if(vector.combinedRaw)1024L*1024L else 1920L*1080L)
}

@Composable
internal fun PlanJCombinedHud(app:AppState,scene:PlanJScene,vector:PlanJProfileRegistry.Vector,
    roles:Set<String>,geometry:PlanJCombinedGeometry,width:Float,height:Float,modifier:Modifier=Modifier){
    val timing=app.timing?:return
    val density=LocalDensity.current
    key(scene.generation,vector,roles,geometry,width,height){
        val leases=remember{HashMap<String,Long>()}
        DisposableEffect(scene){
            roles.forEach{leases[it]=scene.attachPanel(it)}
            onDispose{leases.forEach{(role,id)->scene.retirePanel(role,id)};leases.clear()}
        }
        fun owns(role:String)=leases[role]?.let{scene.ownsPanel(role,it)}==true
        fun failed(reason:String){
            val role=roles.firstOrNull{owns(it)}?:return
            scene.fail(role,reason,leases[role])
        }
        val crop=modifier.offset{IntOffset(geometry.x,geometry.y)}
            .requiredSize(with(density){geometry.width.toDp()},with(density){geometry.height.toDp()}).clipToBounds()
        val content:@Composable ()->Unit={
            Layout(content={
                Box(Modifier.fillMaxSize()){
                    if("map" in roles)MapPanelView(app,timing)
                    if("tower" in roles)TowerPanel(app,timing,width,height,1f)
                }
            }){measurables,constraints->
                val child=measurables.single().measure(Constraints.fixed(width.roundToInt(),height.roundToInt()))
                layout(constraints.maxWidth,constraints.maxHeight){child.place(-geometry.x,-geometry.y)}
            }
        }
        if(vector.combinedRaw){
            val coordinator=remember{HudCombinedRawCoordinator(roles)}
            var broken by remember{mutableStateOf(false)}
            val observed=remember{intArrayOf(0,0)}
            fun qualify(){
                val required=(if(vector.atlas)1 else 0) or (if(vector.instancing)2 else 0) or
                    (if(vector.damage)4 else 0) or (if(vector.swappy)8 else 0) or (if(vector.adpf)16 else 0)
                if(observed[0]==0)return
                for(role in roles)if(owns(role)){
                    if(observed[1] and required==required)scene.activate(role,"RAW_GLES","combined_surface_swap flags="+observed[1])
                    else scene.unavailable(role,"COMBINED_RAW_FLAGS_NOT_OBSERVED")
                }
            }
            SideEffect{coordinator.onLayoutInvalidated={broken=true;failed("COMBINED_RAW_GEOMETRY_CHANGED")}}
            Box(crop.onGloballyPositioned{coordinator.origin(it)}){
                CompositionLocalProvider(LocalHudCombinedRaw provides if(broken)null else coordinator,
                    LocalHudRawSuppressed provides broken){content()}
                if(!broken)AndroidView(factory={ctx->
                    OverlayRawMarkerView(ctx,"combined-full-raw",profile=vector,effective={a,i,d,s,h->
                        observed[1]=(if(a)1 else 0) or (if(i)2 else 0) or (if(d)4 else 0) or (if(s)8 else 0) or (if(h)16 else 0);qualify()
                    },failed={coordinator.presentation(false);broken=true;failed("COMBINED_RAW_OWNER_FAILURE")})
                },modifier=Modifier.fillMaxSize(),onRelease={it.release()},update={view->
                    view.onPresentationChanged={shown->
                        observed[0]=if(shown)1 else 0
                        coordinator.presentation(shown)
                        if(shown)qualify()else{
                            observed[1]=0
                            roles.filter{owns(it)}.forEach{scene.unavailable(it,"COMBINED_RAW_RETIRED")}
                        }
                    };view.update(coordinator.source)
                })
            }
        }else{
            HudPanelSurfaceWithEvidence(crop,true,onPresented={shown->
                for(role in roles)if(owns(role)){
                    if(shown)scene.activate(role,if(role=="map")"HWUI_MAP" else "HWUI","combined_hardware_frame_commit")
                    else scene.unavailable(role,"COMBINED_HWUI_RETIRED")
                }
            },onFailure={failed("COMBINED_HWUI_OWNER_FAILURE")},requiredRoles=roles){
                CompositionLocalProvider(LocalPlanJCombinedHwui provides true){content()}
            }
        }
    }
}

/** Preserve radio without excluding a candidate merely because radio is enabled. */
internal fun planJRadioObstacle(app:AppState):PlanJRect? {
    if(!app.radioOpen||app.timing==null)return null
    val dock=app.radioDockArea
    if(dock!=null)return PlanJRect(dock.x,dock.y,dock.w,dock.h)
    val r=app.radioSpot
    return PlanJRect(r.x,r.y,r.w,r.h)
}
