package app.grandvisor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import kotlin.math.abs

/** The map's unscissored sprites share the panel bounds. Adjacent tower
 * cells share one row viewport. Translate each visible placement once, with
 * its final clip, without retaining any frame or pose slot between calls. */
internal fun appendHudPanel(out: MutableList<OverlaySpritePlacement>,
    sprites: List<OverlaySpritePlacement>, panel: OverlaySpriteClip) {
    if (panel.right <= panel.left || panel.bottom <= panel.top) return
    var previous: OverlaySpriteClip? = null
    var clipped: OverlaySpriteClip? = panel
    for (sprite in sprites) {
        val local = sprite.clip
        if (local !== previous) {
            previous = local
            clipped = if (local == null) panel else {
                val left = maxOf(panel.left, local.left + panel.left)
                val top = maxOf(panel.top, local.top + panel.top)
                val right = minOf(panel.right, local.right + panel.left)
                val bottom = minOf(panel.bottom, local.bottom + panel.top)
                if (right > left && bottom > top) OverlaySpriteClip(left, top, right, bottom) else null
            }
        }
        val clip = clipped ?: continue
        out.add(sprite.copy(x = sprite.x + panel.left, y = sprite.y + panel.top, clip = clip))
    }
}

/** Main-thread owner of exactly two bounded panel sources. The registered
 * renderer receives one immutable frame, with both panel clocks captured
 * once. No new video producer, no drawing into the video decoder surface. */
internal class HudCombinedRawCoordinator(private val requiredRoles:Set<String> = setOf("map","tower")) {
    private class Entry(val token:Any,var source:OverlaySpriteSource,var onPresented:(Boolean)->Unit,
        var position:Offset?=null,var width:Int=0,var height:Int=0,var time:Long=0L,var contentRevision:Long=Long.MIN_VALUE)
    private val entries=LinkedHashMap<String,Entry>(2)
    private var origin:Offset?=null
    private var revision=0L
    private var presented=false
    var onLayoutInvalidated:()->Unit={}
    fun presentation(value:Boolean){
        presented=value;entries.values.toList().forEach{it.onPresented(value)}
    }
    private fun invalidateLayout(){
        if(presented){presentation(false);onLayoutInvalidated()}
    }
    private val roles=listOf("map","tower-full-raw").filter{if(it=="map")"map" in requiredRoles else "tower" in requiredRoles}
    private fun slot(role:String):String=when(role){
        "track-full-raw","edge-full-raw","pit-full-raw"->"map"
        "tower-full-raw"->role
        else->error("Unknown full HUD role")
    }
    // Independent windows cannot reproduce arbitrary Compose scale/rotation.
    // Reject them instead of quietly drawing the wrong panel coordinates.
    private fun axisAlignedOrigin(c:LayoutCoordinates):Offset? {
        if(!c.isAttached)return null
        val p=c.localToRoot(Offset.Zero)
        val x=c.localToRoot(Offset(c.size.width.toFloat(),0f))-p
        val y=c.localToRoot(Offset(0f,c.size.height.toFloat()))-p
        val clip=c.boundsInRoot()
        return p.takeIf{p.x.isFinite()&&p.y.isFinite()&&
            abs(clip.left-p.x)<.01f&&abs(clip.top-p.y)<.01f&&
            abs(clip.width-c.size.width)<.01f&&abs(clip.height-c.size.height)<.01f&&
            abs(x.x-c.size.width)<0.01f&&abs(x.y)<0.01f&&
            abs(y.y-c.size.height)<0.01f&&abs(y.x)<0.01f}
    }
    fun origin(c:LayoutCoordinates) {
        val p=axisAlignedOrigin(c)
        if(origin!=p){invalidateLayout();origin=p;revision++}
    }
    fun update(role:String,token:Any,source:OverlaySpriteSource,onPresented:(Boolean)->Unit) {
        val key=slot(role)
        val previous=entries[key]
        if(previous==null||previous.token!==token){
            invalidateLayout();entries[key]=Entry(token,source,onPresented);revision++
        }else {
            previous.onPresented=onPresented
            if(previous.source!==source){previous.source=source;revision++}
        }
    }
    fun position(role:String,token:Any,c:LayoutCoordinates) {
        val entry=entries[slot(role)]?.takeIf{it.token===token}?:return
        val p=axisAlignedOrigin(c)
        if(entry.position!=p || entry.width!=c.size.width || entry.height!=c.size.height){
            invalidateLayout();entry.position=p;entry.width=c.size.width;entry.height=c.size.height;revision++
        }
    }
    fun remove(role:String,token:Any){
        val key=slot(role)
        if(entries[key]?.token===token){invalidateLayout();entries.remove(key);revision++}
    }
    val source=OverlaySpriteSource({
        for(entry in entries.values){
            val next=entry.source.clock()
            val content=entry.source.contentRevision()
            if(next!=entry.time||content!=entry.contentRevision){entry.time=next;entry.contentRevision=content;revision++}
        }
        revision
    }){_,width,height ->
        val o=origin
        val panels=roles.mapNotNull{entries[it]}
        val out=ArrayList<OverlaySpritePlacement>()
        var proofRoles=0
        if(o!=null && panels.size==roles.size && panels.isNotEmpty() && panels.all{it.position!=null&&it.width>0&&it.height>0}){
            val rectangles=panels.map{
                val p=checkNotNull(it.position)-o
                OverlaySpriteClip(p.x,p.y,p.x+it.width,p.y+it.height)
            }
            if(rectangles.size==2){
                val a=rectangles[0];val b=rectangles[1]
                check(a.right<=b.left||b.right<=a.left||a.bottom<=b.top||b.bottom<=a.top){"overlapping raw HUD panels"}
            }
            for((index,entry) in panels.withIndex()){
                val rect=rectangles[index]
                check(rect.left>=0&&rect.top>=0&&rect.right<=width&&rect.bottom<=height)
                val frame=entry.source.build(entry.time,entry.width,entry.height)
                check(frame.width==entry.width&&frame.height==entry.height)
                if(!frame.ready||frame.sprites.isEmpty())
                    return@OverlaySpriteSource OverlaySpriteFrame(width,height,emptyList(),ready=false)
                val first=out.size
                appendHudPanel(out, frame.sprites, rect)
                // A successful combined swap can prove both roles only if
                // both contributed actual clipped sprites.
                if(out.size==first)return@OverlaySpriteSource OverlaySpriteFrame(width,height,emptyList(),ready=false)
                proofRoles=proofRoles or if(roles[index]=="map")OverlayRendererProofWindows.COMBINED_MAP
                    else OverlayRendererProofWindows.COMBINED_TOWER
            }
        }
        OverlaySpriteFrame(width,height,out,ready=out.isNotEmpty(),combinedProofRoles=proofRoles)
    }.withMediaTime{entries["map"]?.let{it.source.mediaTime(it.time)}}
}
internal val LocalHudCombinedRaw=compositionLocalOf<HudCombinedRawCoordinator?>{null}
// A failed combined layout may overlap. Independent raw windows cannot
// reproduce its painter z order, so the whole pair returns to the exact control.
internal val LocalHudRawSuppressed=compositionLocalOf{false}

@Composable
internal fun HudCombinedRawMember(coordinator:HudCombinedRawCoordinator,role:String,
    modifier:Modifier,source:OverlaySpriteSource,onPresented:(Boolean)->Unit){
    val token=remember(coordinator,role){Any()}
    var coordinates:LayoutCoordinates? by remember(token){mutableStateOf(null)}
    SideEffect{
        coordinator.update(role,token,source,onPresented)
        coordinates?.takeIf{it.isAttached}?.let{coordinator.position(role,token,it)}
    }
    DisposableEffect(coordinator,role,token){onDispose{coordinator.remove(role,token)}}
    // Geometry callbacks cannot register a member. A callback queued by a
    // removed/replaced member is ignored by the token check.
    Box(modifier.onGloballyPositioned{coordinates=it;coordinator.position(role,token,it)})
}

@Composable
internal fun HudCombinedRawSurface(modifier:Modifier=Modifier,content:@Composable ()->Unit){
    var fallback by remember{mutableStateOf(false)}
    val coordinator=remember{HudCombinedRawCoordinator()}
    SideEffect{coordinator.onLayoutInvalidated={fallback=true}}
    Box(modifier.onGloballyPositioned{coordinator.origin(it)}){
        CompositionLocalProvider(LocalHudCombinedRaw provides if(fallback)null else coordinator,
            LocalHudRawSuppressed provides fallback){content()}
        if(!fallback)OverlayMarkerHost(OverlayRendererMode.GLES,Modifier.fillMaxSize(),coordinator.source,
            role="combined-full-raw",rawRequired=true,onRawPresented=coordinator::presentation){coordinator.presentation(false);fallback=true}
    }
}
