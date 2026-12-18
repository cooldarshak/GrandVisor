package app.grandvisor

import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection

/** Reserve half the existing frame budget for markers/labels. Ending flags
 * need three ordered layers; never allocate oversized animated surfaces. */
internal fun hudMapBackgroundFits(width:Int,height:Int,ending:Boolean):Boolean =
    width in 1..1022 && height in 1..1022 &&
        width.toLong()*height*4L*(if(ending)3L else 1L)<=OVERLAY_SPRITE_BYTE_BUDGET/2L

/** Exact ending flag painter (including overlapping pole, glyph and shadow)
 * at the original pulse value. Only one latest pulse asset is kept by this
 * owner. In-flight rasters retain their own bounded immutable leases. */
internal class HudMapBackground(width:Int,height:Int,density:Density,direction:LayoutDirection,
    circuit:DrawScope.()->Unit,events:DrawScope.()->Unit,private val ending:Boolean,
    private val flag:DrawScope.(Float)->Unit) {
    private val w=width
    private val h=height
    private val d=density
    private val dir=direction
    private val base=OverlaySpriteAsset(w,h,d,dir){circuit();if(!ending)events()}
    private val event=if(ending)OverlaySpriteAsset(w,h,d,dir,events)else null
    private var pulseAsset:OverlaySpriteAsset?=null
    private var lastPulse=Float.NaN
    private var key:Pair<Long,Int>?=null
    private var serial=0L
    init{require(hudMapBackgroundFits(w,h,ending))}
    fun revision(epoch:Long,alpha:Float):Long {
        val next=epoch to (if(ending)alpha.toBits()else 0)
        if(next!=key){key=next;serial++}
        return serial
    }
    fun prepend(out:MutableList<OverlaySpritePlacement>,alpha:Float){
        if(ending){
            require(alpha.isFinite()&&alpha in 0f..1f)
            if(lastPulse!=alpha||pulseAsset==null){
                pulseAsset=OverlaySpriteAsset(w,h,d,dir){flag(alpha)}
                lastPulse=alpha
            }
            out.add(0,OverlaySpritePlacement(checkNotNull(event),0f,0f))
            out.add(0,OverlaySpritePlacement(checkNotNull(pulseAsset),0f,0f))
        }
        out.add(0,OverlaySpritePlacement(base,0f,0f))
    }
}
