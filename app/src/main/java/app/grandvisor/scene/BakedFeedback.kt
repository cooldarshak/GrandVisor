package app.grandvisor.scene

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.clipPath
import app.grandvisor.LocalReduceMotion
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlin.math.hypot

/** Proof-only equivalent feedback owned by the clear Compose painter.
 * Material focus/hover state layer and bounded press expansion use the same
 * semantic interaction source as the real control. Native Android ripple
 * animation is not certified by time; only this actual drawn state is.
 * Ordinary sender/TV controls continue using their existing Material ripple. */
@Composable
internal fun Modifier.bakedFeedback(role:String?,source:MutableInteractionSource?,
    circular:Boolean=false,color:Color=LocalContentColor.current):Modifier {
    if(source==null||role==null)return this
    val reduced=LocalReduceMotion.current
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val stateAlpha=animateFloatAsState(if(focused||hovered) .10f else 0f,
        tween(if(reduced)0 else 45,easing=LinearEasing),label="baked-state-layer")
    val expansion=remember(source){Animatable(0f)}
    val pressAlpha=remember(source){Animatable(0f)}
    var origin by remember(source){mutableStateOf(Offset.Unspecified)}
    LaunchedEffect(source,reduced){
        var active:PressInteraction.Press?=null
        source.interactions.filter{it is PressInteraction}.collectLatest{interaction->
            when(interaction){
                is PressInteraction.Press->{
                    active=interaction;origin=interaction.pressPosition
                    expansion.snapTo(0f);pressAlpha.snapTo(0f)
                    coroutineScope{
                        launch{expansion.animateTo(1f,tween(if(reduced)0 else 225,easing=FastOutSlowInEasing))}
                        launch{pressAlpha.animateTo(.10f,tween(if(reduced)0 else 75,easing=LinearEasing))}
                    }
                }
                is PressInteraction.Release,is PressInteraction.Cancel->{
                    val ended=when(interaction){is PressInteraction.Release->interaction.press
                        is PressInteraction.Cancel->interaction.press
                        else->null}
                    if(ended===active){
                        active=null
                        if(pressAlpha.value==0f)pressAlpha.snapTo(.10f)
                        coroutineScope{
                            launch{expansion.animateTo(1f,tween(if(reduced)0 else 150,easing=FastOutSlowInEasing))}
                            launch{pressAlpha.animateTo(0f,tween(if(reduced)0 else 150,easing=LinearEasing))}
                        }
                        origin=Offset.Unspecified
                    }
                }
                else->Unit
            }
        }
    }
    return bakedVisual(role,listOf(color,circular),read={
        val a=pressAlpha.value
        // Expansion and origin are not visual inputs after alpha reaches 0.
        listOf(stateAlpha.value,a,if(a>0f)expansion.value else 0f,
            if(a>0f)origin else Offset.Unspecified)
    }).drawWithContent{
        drawContent()
        val state=stateAlpha.value
        val pressed=pressAlpha.value
        if(state>0f){
            if(circular)drawCircle(color, minOf(size.width,size.height)/2,alpha=state)
            else drawRect(color,alpha=state)
        }
        if(pressed>0f){
            val from=if(origin==Offset.Unspecified||!origin.x.isFinite()||!origin.y.isFinite())center else origin
            val progress=expansion.value.coerceIn(0f,1f)
            val at=from+(center-from)*progress
            val radius=hypot(size.width,size.height)*(.15f+.85f*progress)/2
            // Circular Material buttons use the visible circular silhouette.
            // A row/target uses the original rectangular bounds.
            if(circular){
                val path=androidx.compose.ui.graphics.Path().apply{
                    val rr=minOf(size.width,size.height)/2
                    addOval(androidx.compose.ui.geometry.Rect(center.x-rr,center.y-rr,center.x+rr,center.y+rr))
                }
                clipPath(path){drawCircle(color,radius,at,alpha=pressed)}
            }else clipRect{drawCircle(color,radius,at,alpha=pressed)}
        }
    }
}
