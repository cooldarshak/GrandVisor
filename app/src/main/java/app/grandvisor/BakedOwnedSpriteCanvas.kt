package app.grandvisor

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalView
import app.grandvisor.scene.LocalBakedViewerRevisions

/** No extra bitmap, EGL target or nested retained node. The actual clear
 * presentation records exactly the ordered sprite commands into its canvas. */
internal class OwnedSpriteRevision(private val changed:()->Unit={}) {
    var source:OverlaySpriteSource?=null
    var geometry:List<Float>?=null
        set(value){if(field!=value){field=value;changed()}}
    private var drawnSource:OverlaySpriteSource?=null
    private var drawnGeometry:List<Float>?=null
    private var clock=Long.MIN_VALUE
    private var content=Long.MIN_VALUE
    // Retain only immutable command identities, not raster assets or bitmaps.
    private data class Command(val id:Long,val x:Float,val y:Float,val sx:Float,val sy:Float,
        val rotation:Float,val clip:OverlaySpriteClip?)
    private data class Picture(val geometry:List<Float>,val width:Int,val height:Int,val commands:List<Command>)
    private var picture:Picture?=null
    private var serial=0L
    private var valid=false
    private var requiresPicture=true
    fun visibility(value:Boolean){requiresPicture=value}
    fun captureReady():Boolean=!requiresPicture||(valid&&drawnSource===source&&geometry!=null&&drawnGeometry==geometry)
    fun invalidate(){valid=false}
    fun drawn(s:OverlaySpriteSource,t:Long,c:Long,frame:OverlaySpriteFrame){
        val g=geometry?:return
        val next=Picture(g.toList(),frame.width,frame.height,frame.sprites.map{
            Command(it.asset.damageId,it.x,it.y,it.scaleX,it.scaleY,it.rotationDegrees,it.clip)
        })
        val different=next!=picture
        if(different){picture=next;serial++}
        drawnSource=s;drawnGeometry=g;clock=t;content=c;valid=true
        if(different)changed()
    }
    fun revision():Long?{
        val s=source?:return null
        if(!valid||drawnSource!==s||geometry==null||drawnGeometry!=geometry)return null
        if(s.clock()!=clock||s.contentRevision()!=content)return null
        return serial
    }
}
@Composable
internal fun BakedOwnedSpriteCanvas(role:String,modifier:Modifier,source:OverlaySpriteSource,allowEmpty:Boolean=false,visible:Boolean=true,onReady:((Boolean)->Unit)?=null,failed:()->Unit){
    val tree=checkNotNull(LocalBakedViewerRevisions.current)
    val owned=remember(tree,role){OwnedSpriteRevision(tree::childChanged)}
    val readiness=remember(owned){HudFrameReadiness()}
    val current=rememberUpdatedState(source)
    val failure=rememberUpdatedState(failed)
    val readyCallback=rememberUpdatedState(onReady)
    val lifecycle=remember(owned){BooleanArray(2)}
    val view=LocalView.current
    SideEffect{owned.visibility(visible);if(owned.source!==source){owned.source=source;tree.childChanged()}}
    DisposableEffect(tree,owned){
        lifecycle[0]=true
        val admitted=tree.addFrameOwner(owned,role,owned::revision,owned::captureReady)
        onDispose{lifecycle[0]=false;owned.invalidate();tree.remove(owned,admitted)}
    }
    Canvas(modifier.onGloballyPositioned{coordinates->
        if(!coordinates.isAttached){owned.geometry=null;return@onGloballyPositioned}
        val w=coordinates.size.width.toFloat();val h=coordinates.size.height.toFloat()
        val a=coordinates.localToRoot(Offset.Zero)
        val b=coordinates.localToRoot(Offset(w,0f))
        val c=coordinates.localToRoot(Offset(0f,h))
        val clipped=coordinates.boundsInRoot()
        owned.geometry=listOf(a.x,a.y,b.x,b.y,c.x,c.y,w,h,clipped.left,clipped.top,clipped.right,clipped.bottom).takeIf{it.all(Float::isFinite)&&w>0f&&h>0f}
    }){
        owned.invalidate()
        try{
            val s=current.value
            val t=s.clock();val c=s.contentRevision()
            val frame=s.build(t,size.width.toInt(),size.height.toInt())
            if(!readiness.observe(frame.ready&&(allowEmpty||frame.sprites.isNotEmpty()),android.os.SystemClock.uptimeMillis())){
                // A missing text layout is not a certified transparent frame.
                if(visible&&readyCallback.value!=null){
                    lifecycle[1]=false
                    view.post{if(lifecycle[0])readyCallback.value?.invoke(false)}
                }
                view.postInvalidateOnAnimation()
                return@Canvas
            }
            require(frame.sprites.size<=1024)
            val assets=frame.sprites.map{it.asset}.distinct()
            require(assets.size<=128&&assets.sumOf{it.bytes}<=OVERLAY_SPRITE_BYTE_BUDGET)
            if(!visible){
                if(!lifecycle[1]){lifecycle[1]=true;view.post{if(lifecycle[0])readyCallback.value?.invoke(true)}}
                return@Canvas
            }
            val canvas=drawContext.canvas.nativeCanvas
            frame.sprites.forEach{it.draw(canvas)}
            if(frame.ready&&s.clock()==t&&s.contentRevision()==c){
                owned.drawn(s,t,c,frame)
                if(!lifecycle[1]&&readyCallback.value!=null){lifecycle[1]=true;view.post{if(lifecycle[0])readyCallback.value?.invoke(true)}}
            }
        }catch(error:RuntimeException){
            android.util.Log.w("PitwallCast","BAKED_OWNED_SPRITE_FALLBACK",error)
            view.post{if(lifecycle[0]){readyCallback.value?.invoke(false);failure.value()}}
        }
    }
}
