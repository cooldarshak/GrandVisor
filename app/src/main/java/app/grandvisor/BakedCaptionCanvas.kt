package app.grandvisor

import android.graphics.Bitmap
import android.text.Spanned
import android.view.View
import android.view.accessibility.CaptioningManager
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import app.grandvisor.scene.bakedVisual
import kotlin.math.roundToInt

/** Standard Media3 immutable cue content. Unknown/custom spans or mutable
 * bitmaps retain the original AndroidView path and cannot authorize reuse. */
@OptIn(UnstableApi::class)
internal fun bakedCaptionInputsSupported(cues:List<Cue>):Boolean {
    if(cues.size>64)return false
    return cues.all{cue->
        val bitmap=cue.bitmap
        if(bitmap!=null&&(bitmap.isRecycled||bitmap.isMutable||bitmap.config==Bitmap.Config.HARDWARE))return@all false
        val text=cue.text
        if(text==null)return@all true
        if(text.length>16_384)return@all false
        if(text !is Spanned)return@all text is String
        val spans=text.getSpans(0,text.length,Any::class.java)
        spans.size<=128&&spans.all{span->
            span.javaClass.name in setOf(
                "android.text.style.StyleSpan","android.text.style.TypefaceSpan",
                "android.text.style.ForegroundColorSpan","android.text.style.BackgroundColorSpan",
                "android.text.style.UnderlineSpan","android.text.style.StrikethroughSpan",
                "android.text.style.AbsoluteSizeSpan","android.text.style.RelativeSizeSpan",
                "android.text.style.SuperscriptSpan","android.text.style.SubscriptSpan",
                "android.text.style.AlignmentSpan\$Standard","android.text.style.LocaleSpan",
                "androidx.media3.common.text.HorizontalTextInVerticalContextSpan",
                "androidx.media3.common.text.RubySpan","androidx.media3.common.text.TextEmphasisSpan")
        }
    }
}

/** Draw the actual Media3 SubtitleView into the authorised-clear root canvas.
 * No new decoder, GPU readback or bitmap cache. Normal phone/TV captions stay
 * on their AndroidView/PlayerView route. A detached view has no independently
 * scheduled drawing; every update is drawn with the root's actual canvas. */
@OptIn(UnstableApi::class)
@Composable
internal fun BakedCaptionCanvas(player:Player,cues:List<Cue>,publication:Long,
    appearance:CaptionAppearance,modifier:Modifier) {
    val context=LocalContext.current
    val direction=LocalLayoutDirection.current
    val manager=remember(context){context.getSystemService(CaptioningManager::class.java)}
    var userRevision by remember(manager){mutableLongStateOf(0L)}
    DisposableEffect(manager){
        val listener=object:CaptioningManager.CaptioningChangeListener(){
            override fun onEnabledChanged(enabled:Boolean){userRevision++}
            override fun onFontScaleChanged(fontScale:Float){userRevision++}
            override fun onUserStyleChanged(userStyle:CaptioningManager.CaptionStyle){userRevision++}
            override fun onLocaleChanged(locale:java.util.Locale?){userRevision++}
        }
        manager?.addCaptioningChangeListener(listener)
        onDispose{manager?.removeCaptioningChangeListener(listener)}
    }
    val subtitle=remember(context,player){
        SubtitleView(context).apply {
            isClickable=false;isFocusable=false
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setViewType(SubtitleView.VIEW_TYPE_CANVAS)
            setBottomPaddingFraction(0.13f)
        }
    }
    DisposableEffect(subtitle){onDispose{subtitle.setCues(emptyList())}}
    // All cue kinds still use the real SubtitleView painter in the private
    // capture. An unsupported span/bitmap never authorizes reuse, but it is
    // not omitted from the fresh frame merely because ownership is unknown.
    Canvas(modifier.bakedVisual("captions",listOf(player,publication,appearance,userRevision,direction),
        read={
            if(!bakedCaptionInputsSupported(cues))null
            else listOf(userRevision)+cues.map{it.bitmap?.generationId}
        })){
        val w=size.width.roundToInt();val h=size.height.roundToInt()
        if(w<=0||h<=0)return@Canvas
        subtitle.layoutDirection=if(direction==LayoutDirection.Rtl)View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        subtitle.applyCaptionAppearance(appearance)
        subtitle.setCues(cues)
        subtitle.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY))
        subtitle.layout(0,0,w,h)
        subtitle.draw(drawContext.canvas.nativeCanvas)
    }
}
