package app.grandvisor.scene

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign

/** Explicit owner of an audited visual leaf/group. This is not a generic
 * subtree fingerprint: callers enumerate the actual painter inputs and
 * text layouts. Unknown independently drawn content must register separately.
 * Geometry and publication are sealed only after the real draw succeeds. */
internal class BakedVisualOwner(private val changed:()->Unit={}, private val clippedLeaf:Boolean=false) {
    private data class Basis(val input:List<Any?>,val geometry:List<Float>,val text:List<TextLayoutResult>)
    private data class Picture(val basis:Basis,val external:List<Any?>)
    private var staticBasis:Basis?=null
    private var invisibleBasis:Basis?=null
    // Root invalidation cannot invalidate a retained descendant graphics layer.
    // Observe this state in the owning draw, so a layout/configuration change
    // schedules the actual leaf to draw again even at a paused media clock.
    private val drawWake=mutableLongStateOf(0L)
    private var wakeSerial=0L
    private fun invalidateOwner(){
        drawn=null
        clippedPicture=null
        staticBasis=null
        invisibleBasis=null
        drawWake.longValue=++wakeSerial
        changed()
    }
    private var key:List<Any?>?=null
    private var expected:Map<String,String> = emptyMap()
    private val layouts=LinkedHashMap<String,TextLayoutResult>(8)
    var geometry:List<Float>?=null
        set(value){if(field!=value){field=value;invalidateOwner()}}
    var extra:()->List<Any?>?={emptyList()}
    private var drawn:Picture?=null
    private var serial=0L
    private var clippedPicture:Picture?=null
    fun configure(input:List<Any?>,texts:Map<String,String>,read:()->List<Any?>?){
        require(texts.size<=16)
        val next=input.toList();val required=texts.toMap()
        extra=read
        if(key!=next||expected!=required){key=next;expected=required;layouts.keys.retainAll(expected.keys);invalidateOwner()}
    }
    // Text leaves are explicitly clipped below. A measured zero-area text
    // leaf contributes no pixels; do not wait for a layout/draw callback
    // that Compose may legitimately omit for a fully clipped child.
    fun permitsClippedText():Boolean=clippedLeaf&&expected.isNotEmpty()
    private fun invisibleText():Boolean {
        val g=geometry?:return false
        return permitsClippedText()&&(g[8]>=g[10]||g[9]>=g[11])
    }
    fun layout(id:String,value:TextLayoutResult){
        if((id in expected||key==null&&layouts.size<16)&&layouts[id]!=value){layouts[id]=value;invalidateOwner()}
    }
    private fun basis():Basis? {
        staticBasis?.let{return it}
        val k=key?:return null
        val g=geometry?:return null
        val text=ArrayList<TextLayoutResult>(expected.size)
        for((id,value) in expected){
            val layout=layouts[id]?:return null
            if(layout.layoutInput.text.text!=value)return null
            text.add(layout)
        }
        return Basis(k,g,text).also{staticBasis=it}
    }
    private fun current():Picture? {
        // Keep live independently drawn inputs read at every certification
        // (and before AND after actual drawing).
        val b=basis()?:return null
        return Picture(b,extra()?.toList()?:return null)
    }
    fun revision():Long?=try{
        if(invisibleText()){
            val b=invisibleBasis?:Basis(checkNotNull(key),checkNotNull(geometry),emptyList()).also{invisibleBasis=it}
            val empty=Picture(b,checkNotNull(extra()).toList())
            if(clippedPicture!=empty){clippedPicture=empty;serial++}
            serial
        }else{
            clippedPicture=null
            current()?.takeIf{it==drawn}?.let{serial}
        }
    }catch(_:RuntimeException){null}
    fun draw(content:()->Unit){
        drawWake.longValue
        val before=current()
        val previous=drawn
        drawn=null
        content()
        if(before!=null&&before==current()){
            val different=previous!=before
            if(different)serial++
            drawn=before
            if(different)changed()
        }
    }
    fun diagnostic():String=when{
        key==null->"unconfigured"
        geometry==null->"unplaced"
        invisibleText()->"clipped"
        expected.keys.any{it !in layouts}->"missing-text-layout"
        expected.any{(id,text)->layouts[id]?.layoutInput?.text?.text!=text}->"stale-text-layout"
        drawn==null->"awaiting-owner-draw"
        else->"drawn-picture-mismatch"
    }
    fun clear(){drawn=null;clippedPicture=null;staticBasis=null;invisibleBasis=null;geometry=null;layouts.clear()}
}

@Composable
internal fun rememberBakedRole(prefix:String):String? {
    val tree=LocalBakedViewerRevisions.current?:return null
    return remember(tree,prefix){tree.allocateRole(prefix)}
}

@Composable
internal fun rememberBakedVisualOwner(role:String?,key:List<Any?>,texts:Map<String,String> = emptyMap(),
    clippedLeaf:Boolean=false,read:()->List<Any?>?={emptyList()}):BakedVisualOwner? {
    val tree=LocalBakedViewerRevisions.current?:return null
    if(role==null)return null
    val density=LocalDensity.current
    val direction=LocalLayoutDirection.current
    val config=LocalConfiguration.current
    val owner=remember(tree,role,clippedLeaf){BakedVisualOwner(tree::childChanged,clippedLeaf)}
    SideEffect{owner.configure(key+listOf(density.density,density.fontScale,direction,
        config.uiMode,config.locales.toLanguageTags(),config.densityDpi),texts,read)}
    DisposableEffect(tree,role,owner){
        val admitted=tree.addSupplemental(owner,role,owner::revision,owner::diagnostic)
        onDispose{owner.clear();tree.remove(owner,admitted)}
    }
    return owner
}
internal fun Modifier.bakedVisualOwner(owner:BakedVisualOwner?):Modifier {
    if(owner==null)return this
    return onGloballyPositioned{c->
        if(!c.isAttached){owner.geometry=null;return@onGloballyPositioned}
        val w=c.size.width.toFloat();val h=c.size.height.toFloat()
        val a=c.localToRoot(Offset.Zero);val b=c.localToRoot(Offset(w,0f));val d=c.localToRoot(Offset(0f,h))
        val clipped=c.boundsInRoot()
        owner.geometry=listOf(a.x,a.y,b.x,b.y,d.x,d.y,w,h,clipped.left,clipped.top,clipped.right,clipped.bottom).takeIf{it.all(Float::isFinite)&&((w>0f&&h>0f)||(owner.permitsClippedText()&&w>=0f&&h>=0f))}
    }.drawWithContent{owner.draw{drawContent()}}
}
@Composable
internal fun Modifier.bakedVisual(role:String?,key:List<Any?>,read:()->List<Any?>?={emptyList()}):Modifier =
    bakedVisualOwner(rememberBakedVisualOwner(role,key,read=read))

@Composable
internal fun BakedTrackedText(owner:BakedVisualOwner?,id:String,text:String,style:TextStyle,
    modifier:Modifier=Modifier,maxLines:Int=Int.MAX_VALUE,overflow:TextOverflow=TextOverflow.Clip,textAlign:TextAlign?=null) {
    if(owner==null)Text(text=text,style=style,modifier=modifier,maxLines=maxLines,overflow=overflow,textAlign=textAlign)
    else Text(text=text,style=style,modifier=modifier,maxLines=maxLines,overflow=overflow,textAlign=textAlign,
        onTextLayout={owner.layout(id,it)})
}
@Composable
internal fun BakedVisualText(role:String?,text:String,style:TextStyle,modifier:Modifier=Modifier,
    maxLines:Int=Int.MAX_VALUE,overflow:TextOverflow=TextOverflow.Clip,textAlign:TextAlign?=null) {
    val owner=if(LocalBakedViewerRevisions.current!=null)rememberBakedVisualOwner(role,listOf(text,style,maxLines,overflow,textAlign),mapOf("text" to text),clippedLeaf=true)else null
    BakedTrackedText(owner,"text",text,style,(if(owner!=null)modifier.clipToBounds().bakedVisualOwner(owner)else modifier),maxLines,overflow,textAlign)
}

/** Private clear capture only. The normal Material/RenderThread indication
 * is left untouched outside the experiment. The owner draws the bounded
 * state layer and press expansion itself, so recovery follows exact drawn
 * alpha/radius rather than a guessed native RippleDrawable timeout. */
@Composable
internal fun rememberBakedInteractionSource(role:String?):MutableInteractionSource? {
    val tree=LocalBakedViewerRevisions.current?:return null
    if(role==null)return null
    return remember(tree,role){MutableInteractionSource()}
}
