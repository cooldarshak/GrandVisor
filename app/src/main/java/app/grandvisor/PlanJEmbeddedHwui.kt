package app.grandvisor

import android.content.Context
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.viewinterop.AndroidView

/** A separate ComposeView/HWUI display-list root in the ordinary window.
 * Unlike a topmost SurfaceView it is clipped, stacked, transformed, blended
 * and hit-tested by the existing viewer. No extra video surface or readback.
 * This is an embedded host, NOT independent SurfaceControl composition. */
private class EmbeddedHwuiView(context:Context,private val proof:PlanJHostedDrawProof):FrameLayout(context){
    private var epoch=0L
    private var released=false
    private var queued=false
    private var presented=false
    private var commitCallback:Runnable?=null
    private var observer:android.view.ViewTreeObserver?=null
    private var attempts=0
    private var commitPendingSince=0L
    private val retry=object:Runnable{
        override fun run(){
            if(released||presented||!isAttachedToWindow||child==null||width<=0||height<=0)return
            if(attempts++>=120){
                android.util.Log.w("PitwallOverlayPerf","EMBEDDED_HWUI_COMMIT_TIMEOUT epoch=$epoch size=${width}x$height painterReady=${proof.ready} accelerated=$isHardwareAccelerated pending=$queued attached=$isAttachedToWindow")
                return
            }
            // A static timing-only window may never schedule another frame
            // after a callback was registered during its draw traversal.
            // Register BEFORE invalidating the next frame, never fake proof.
            val now=android.os.SystemClock.uptimeMillis()
            if(queued&&(observer!==viewTreeObserver||now-commitPendingSince>=500L))cancelCommit()
            if(proof.ready&&isHardwareAccelerated&&!queued){
                val tree=viewTreeObserver
                if(tree.isAlive){
                    val current=epoch;val v=child
                    val callback=object:Runnable{
                        override fun run(){
                            // A submitted hardware frame may finish after a retry has
                            // installed another callback. Accept either callback for
                            // the SAME live host/root epoch; retirement still rejects
                            // all old callbacks. Never starve slow RenderThread commits.
                            main.post{
                                if(!released&&current==epoch&&isAttachedToWindow&&width>0&&height>0&&child===v&&viewTreeObserver===tree&&!presented&&proof.ready){
                                    if(onPresented()){
                                        presented=true;cancelProof()
                                    }
                                }
                            }
                        }
                    }
                    queued=true;observer=tree;commitCallback=callback;commitPendingSince=now
                    tree.registerFrameCommitCallback(callback)
                }
            }
            child?.invalidate();postInvalidateOnAnimation()
            rootView.postInvalidateOnAnimation()
            main.postDelayed(this,100L)
        }
    }
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    var onPresented:()->Boolean={false}
    var onInvalidated:()->Unit={}
    var onInteractionFinished:()->Unit={}
    private var child:ComposeView?=null
    fun mount(parent:CompositionContext,content:@Composable ()->Unit){
        check(child==null)
        child=ComposeView(context).apply{
            setParentCompositionContext(parent)
            setContent(content)
        }.also{addView(it,FrameLayout.LayoutParams(-1,-1))}
    }
    override fun onAttachedToWindow(){
        super.onAttachedToWindow()
        if(!released){attempts=0;main.post(retry)}
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        if(released||w==oldw&&h==oldh)return
        // Old hardware commit callbacks and painter observations cannot prove
        // the new geometry. Wait for the first real draw at its current size.
        resetProof()
        if(isAttachedToWindow&&w>0&&h>0)main.post(retry)
    }
    private fun resetProof(){
        cancelProof();epoch++;presented=false;attempts=0;proof.reset();onInvalidated()
    }
    private fun cancelCommit(){
        commitCallback?.let{callback->observer?.takeIf{it.isAlive}?.unregisterFrameCommitCallback(callback)}
        commitCallback=null;observer=null;queued=false;commitPendingSince=0L
    }
    private fun cancelProof(){main.removeCallbacks(retry);cancelCommit()}
    override fun dispatchTouchEvent(event:android.view.MotionEvent):Boolean{
        val handled=super.dispatchTouchEvent(event)
        if(event.actionMasked==android.view.MotionEvent.ACTION_UP||event.actionMasked==android.view.MotionEvent.ACTION_CANCEL)onInteractionFinished()
        return handled
    }
    override fun onDetachedFromWindow(){
        resetProof()
        super.onDetachedFromWindow()
    }
    fun release(){
        if(released)return
        released=true;resetProof()
        child?.disposeComposition();child=null;removeAllViews()
    }
}

@Composable
internal fun PlanJEmbeddedHwui(role:String,scene:PlanJScene,backend:String,detail:String,
    modifier:Modifier=Modifier.fillMaxSize(),onInteractionFinished:()->Unit={},content:@Composable ()->Unit){
    val parent=rememberCompositionContext()
    val latest=rememberUpdatedState(content)
    val density=rememberUpdatedState(LocalDensity.current)
    val direction=rememberUpdatedState(LocalLayoutDirection.current)
    val proof=rememberUpdatedState(detail)
    val drawProof=remember(scene,role){PlanJHostedDrawProof(setOf(role))}
    val lease=remember(scene,role){longArrayOf(0L)}
    DisposableEffect(scene,role){
        lease[0]=scene.attachPanel(role)
        onDispose{scene.retirePanel(role,lease[0]);lease[0]=0L}
    }
    AndroidView(factory={ctx->EmbeddedHwuiView(ctx,drawProof).apply{
        mount(parent){CompositionLocalProvider(LocalDensity provides density.value,LocalLayoutDirection provides direction.value,LocalPlanJHostedDrawProof provides drawProof){latest.value()}}
    }},modifier=modifier,onRelease={it.release()},update={view->
        view.onPresented={
            if(scene.ownsPanel(role,lease[0])){
                scene.activate(role,backend,"embedded_hwui_frame_commit "+proof.value);true
            }else false
        }
        view.onInvalidated={scene.invalidatePanel(role,lease[0])}
        view.onInteractionFinished=onInteractionFinished
    })
}
