package app.grandvisor

import androidx.compose.material3.Text
import app.grandvisor.scene.BakedVisualText
import app.grandvisor.scene.LocalBakedViewerRevisions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection

/** Main-owned exact layouts from the existing Text composables. No second
 * typography/layout implementation, GPU readback or full panel bitmap.
 * Text layout, semantics and focus remain in Compose, visual draw suppressed
 * only for the explicit clear raw panel candidate. */
internal class HudTowerTextCapture(private val density:Density,private val direction:LayoutDirection) {
    var suppressVisuals by mutableStateOf(false)
    private data class Item(val token:Any,var layout:TextLayoutResult?=null,var position:Offset?=null,
        var asset:OverlaySpriteAsset?=null,var coordinates:LayoutCoordinates?=null)
    private val items=LinkedHashMap<String,Item>()
    private data class Backdrop(val key:List<Any>,val asset:OverlaySpriteAsset)
    private val backgrounds=LinkedHashMap<String,Backdrop>(4)
    private var origin:LayoutCoordinates?=null
    private var rowCoordinates:LayoutCoordinates?=null
    private var viewport:OverlaySpriteClip?=null
    var revision=0L
        private set
    fun register(key:String,token:Any) {
        check(items.size<32 || key in items)
        if(items[key]?.token!==token){items[key]=Item(token);backgrounds.remove(key);revision++}
    }
    fun remove(key:String,token:Any) {
        if(items[key]?.token===token){items.remove(key);backgrounds.remove(key);revision++}
    }
    fun layout(key:String,token:Any,result:TextLayoutResult) {
        val i=items[key]?.takeIf{it.token===token}?:return
        if(i.layout!=result){i.layout=result;i.asset=null;revision++}
    }
    fun position(key:String,token:Any,c:LayoutCoordinates) {
        val i=items[key]?.takeIf{it.token===token}?:return
        if(!c.isAttached)return
        i.coordinates=c
        refreshPosition(i)
    }
    private fun refreshPosition(i:Item){
        val root=origin?.takeIf{it.isAttached}
        val c=i.coordinates?.takeIf{it.isAttached}
        val p=if(root!=null&&c!=null)root.localPositionOf(c,Offset.Zero)else null
        if(i.position!=p){i.position=p;revision++}
    }
    fun origin(c:LayoutCoordinates) {
        if(!c.isAttached)return
        origin=c
        items.values.forEach{refreshPosition(it)}
        refreshRows()
    }
    fun rows(c:LayoutCoordinates) {rowCoordinates=c;refreshRows()}
    private fun refreshRows(){
        val root=origin?.takeIf{it.isAttached}
        val c=rowCoordinates?.takeIf{it.isAttached}
        val rect=if(root!=null&&c!=null){
            val p=root.localPositionOf(c,Offset.Zero)
            val q=root.localPositionOf(c,Offset(c.size.width.toFloat(),c.size.height.toFloat()))
            OverlaySpriteClip(p.x,p.y,q.x,q.y)
        }else null
        if(viewport!=rect){viewport=rect;revision++}
    }
    fun rowsBounds():OverlaySpriteClip?=viewport
    /** Solid rounded background of the actual captured text with symmetric padding. */
    fun appendBackdrop(key:String,color:Color,padX:Int,padY:Int,radius:Float,
        out:MutableList<OverlaySpritePlacement>):Boolean {
        if(origin?.isAttached!=true)return false
        val i=items[key]?:return false
        val layout=i.layout?:return false
        val p=i.position?:return false
        val w=layout.size.width+2*padX
        val h=layout.size.height+2*padY
        if(w<=0||h<=0)return true
        check(w<=1024&&h<=1024&&w.toLong()*h*4L<=OVERLAY_SPRITE_BYTE_BUDGET)
        val style=listOf(w,h,color,radius)
        val cached=backgrounds[key]
        val asset=if(cached?.key==style)cached.asset else {
            check(backgrounds.size<4||key in backgrounds)
            OverlaySpriteAsset(w,h,density,direction){drawRoundRect(color,cornerRadius=CornerRadius(radius))}
                .also{backgrounds[key]=Backdrop(style,it)}
        }
        out+=OverlaySpritePlacement(asset,p.x-padX,p.y-padY)
        return true
    }
    fun append(keys:List<String>,out:MutableList<OverlaySpritePlacement>):Boolean {
        if(origin?.isAttached!=true)return false
        if(keys.any{items[it]?.layout==null||items[it]?.position==null})return false
        for(key in keys) {
            val i=checkNotNull(items[key]);val layout=checkNotNull(i.layout)
            val p=checkNotNull(i.position)
            if(layout.size.width==0||layout.size.height==0)continue
            check(layout.size.width<=1024&&layout.size.height<=1024&&
                layout.size.width.toLong()*layout.size.height*4L<=OVERLAY_SPRITE_BYTE_BUDGET)
            val asset=i.asset?:OverlaySpriteAsset(layout.size.width,layout.size.height,density,direction){
                drawText(layout,topLeft=Offset.Zero)
            }.also{i.asset=it}
            out+=OverlaySpritePlacement(asset,p.x,p.y)
        }
        return true
    }
}

@Composable
internal fun TowerCapturedText(text:String,style:TextStyle,modifier:Modifier=Modifier,
    textAlign:TextAlign?=null,maxLines:Int=1,capture:HudTowerTextCapture?=null,captureKey:String="",bakedNamespace:String="tower") {
    if(capture==null){
        if(LocalBakedViewerRevisions.current!=null&&captureKey.isNotEmpty())
            BakedVisualText("hud-label:$bakedNamespace:$captureKey",text,style,modifier,maxLines,textAlign=textAlign)
        else Text(text=text,style=style,textAlign=textAlign,maxLines=maxLines,modifier=modifier)
    }
    else {
        val token=remember(capture,captureKey){Any()}
        // Text's initial measure/layout can precede the registration effect.
        // Retain only the latest callback for this token and replay it on
        // registration; static text may otherwise never publish again.
        val pendingLayout=remember(token){arrayOfNulls<TextLayoutResult>(1)}
        val pendingPosition=remember(token){arrayOfNulls<LayoutCoordinates>(1)}
        DisposableEffect(capture,captureKey,token){
            capture.register(captureKey,token)
            pendingLayout[0]?.let{capture.layout(captureKey,token,it)}
            pendingPosition[0]?.takeIf{it.isAttached}?.let{capture.position(captureKey,token,it)}
            onDispose{capture.remove(captureKey,token);pendingLayout[0]=null;pendingPosition[0]=null}
        }
        Text(text=text,style=style,textAlign=textAlign,maxLines=maxLines,
            modifier=modifier.onGloballyPositioned{pendingPosition[0]=it;capture.position(captureKey,token,it)}.drawWithContent{if(!capture.suppressVisuals)drawContent()},
            onTextLayout={pendingLayout[0]=it;capture.layout(captureKey,token,it)})
    }
}
