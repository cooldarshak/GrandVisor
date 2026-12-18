package app.grandvisor

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.SurfaceControlViewHost
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/** Complete panel candidate using public API30 SurfacePackage embedding.
 * It preserves the existing Compose painter and semantic tree rather than
 * flattening them into an opaque bitmap. This is NOT raw GLES or HWC proof.
 * Only use in the clear, non-overlapping proof layout. The producer's
 * lifetime belongs to ViewHost/HWUI; no holder surface accessed on a worker. */
internal class HudPanelSurfaceView(context:Context,
    private val parentComposition:CompositionContext,
    private val content:@Composable ()->Unit,
    private val requiredRoles:Set<String> = emptySet(),
    private val failed:()->Unit):SurfaceView(context),SurfaceHolder.Callback {
    var onPresentationChanged:(Boolean)->Unit={}
    var onInteractionFinished:()->Unit={}
    private var released=false
    private var layer:SurfaceControl?=null
    // On API31-33 SurfacePackage has no public child SurfaceControl accessor.
    // Attach the API31-33 package before requesting a frame; it cannot be hidden via public child control.
    private var packageAttached=false
    private var committed=false
    private var published=false
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private var proofRetry:Runnable?=null
    private var proofTimeout:Runnable?=null
    private var commitObserver:android.view.ViewTreeObserver?=null
    private var commitCallback:Runnable?=null
    private var commitPendingSince=0L
    private fun cancelCommit(){
        val callback=commitCallback
        if(callback!=null)commitObserver?.takeIf{it.isAlive}?.unregisterFrameCommitCallback(callback)
        commitCallback=null;commitObserver=null;commitPendingSince=0L
    }
    private fun cancelProof(){
        proofRetry?.let{main.removeCallbacks(it)};proofRetry=null
        proofTimeout?.let{main.removeCallbacks(it)};proofTimeout=null
        cancelCommit()
    }
    internal fun proofState():String="epoch=$epoch size=${w}x$h draws=$draws attached=$packageAttached committed=$committed published=$published pending=${commitCallback!=null} quarantined=$quarantined"
    private fun publish(){
        if(!committed||!packageAttached||published)return
        if(Build.VERSION.SDK_INT>=34){ // publish committed child
            val child=layer?:return
            if(!child.isValid)return
            SurfaceControl.Transaction().use{it.setVisibility(child,true).apply()}
        }
        published=true;cancelProof();onPresentationChanged(true)
    }
    private var host:SurfaceControlViewHost?=null
    private var embedded:ComposeView?=null
    private var admitted=false
    private var epoch=0L
    private var quarantined=false
    private var w=0;private var h=0
    var draws=0L
        private set
    val active:Boolean get()=!quarantined && host!=null && published && draws>0
    val area:Long get()=w.toLong()*h
    init {
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.addCallback(this)
    }
    override fun surfaceCreated(holder:SurfaceHolder)=Unit
    override fun surfaceChanged(holder:SurfaceHolder,format:Int,width:Int,height:Int) {
        if(released||!isAttachedToWindow || width<=0 || height<=0)return
        // Full panel may not allocate an atlas-sized padded target. Bound
        // area to 1080p, and count actual dimensions in evidence.
        if(width.toLong()*height>1920L*1080L || quarantined) { retire();failCurrent();return }
        if(host!=null && w==width && h==height)return
        try {
            // A resized host is a different geometry epoch. Do not present a
            // stretched old buffer or count an uncommitted relayout as active.
            if(host!=null)retire()
            if(quarantined){failCurrent();return}
            run {
                if(!HudRawSurfaceAdmission.acquire()){failCurrent();return}
                admitted=true
                val generation=++epoch
                val lifecycle=checkNotNull(findViewTreeLifecycleOwner())
                val saved=checkNotNull(findViewTreeSavedStateRegistryOwner())
                val actual=SurfaceControlViewHost(context,checkNotNull(display),checkNotNull(hostToken))
                host=actual
                val proof=PlanJHostedDrawProof(requiredRoles)
                val view=ComposeView(context).apply {
                    setViewTreeLifecycleOwner(lifecycle)
                    setViewTreeSavedStateRegistryOwner(saved)
                    setParentCompositionContext(parentComposition)
                    setContent {
                        androidx.compose.runtime.CompositionLocalProvider(LocalPlanJHostedDrawProof provides proof){content()}
                    }
                    viewTreeObserver.addOnDrawListener {
                        if(epoch==generation&&host===actual){
                            draws++
                        }
                    }
                }
                embedded=view
                draws=0
                // Public API30 overload; the WindowManager.LayoutParams
                // overload is hidden, and the new host-specific one is API37.
                // The embedded hierarchy owns its own touch stream. Notify
                // the outer viewer only AFTER dispatching UP/CANCEL, so the
                // lock affordance cannot retire a host mid tap/long press.
                val touchRoot=object:android.widget.FrameLayout(context){
                    override fun dispatchTouchEvent(event:android.view.MotionEvent):Boolean{
                        val handled=super.dispatchTouchEvent(event)
                        if(event.actionMasked==android.view.MotionEvent.ACTION_UP||event.actionMasked==android.view.MotionEvent.ACTION_CANCEL){
                            post{if(epoch==generation&&host===actual&&published)onInteractionFinished()}
                        }
                        return handled
                    }
                }.apply{addView(view,android.widget.FrameLayout.LayoutParams(-1,-1))}
                actual.setView(touchRoot,width,height)
                val pkg=checkNotNull(actual.surfacePackage)
                if(Build.VERSION.SDK_INT>=34){ // acquire public child control
                    var transferred=false
                    try{
                        val child=pkg.surfaceControl
                        check(child.isValid)
                        SurfaceControl.Transaction().use{it.setVisibility(child,false).apply()}
                        setChildSurfacePackage(pkg)
                        transferred=true;layer=child;packageAttached=true
                    }catch(error:RuntimeException){if(!transferred)pkg.release();throw error}
                }else{
                    try{setChildSurfacePackage(pkg);packageAttached=true}
                    catch(error:RuntimeException){pkg.release();throw error}
                }
                // Register BEFORE scheduling the next frame, not inside the
                // draw traversal. A static/paused windowless renderer may not
                // otherwise produce the next frame on which commit is delivered.
                // Retry only during initial admission, never steady playback.
                val retry=object:Runnable{
                    override fun run(){
                        if(epoch!=generation||host!==actual||published)return
                        try{
                            val now=android.os.SystemClock.uptimeMillis()
                            val observer=view.viewTreeObserver
                            // A callback can be lost on a retired/replaced VTO
                            // or a traversal without submission. Rearm safely.
                            if(commitCallback!=null&&(commitObserver!==observer||now-commitPendingSince>=500L))cancelCommit()
                            if(packageAttached&&view.isAttachedToWindow&&view.isHardwareAccelerated&&proof.ready&&draws>0&&observer.isAlive&&commitCallback==null){
                                val callback=object:Runnable{
                                    override fun run(){
                                        main.post{
                                            // A slow submitted frame is still valid for
                                            // this host even if a retry is already armed.
                                            if(epoch==generation&&host===actual&&view.viewTreeObserver===observer&&!published){
                                                cancelCommit()
                                                if(proof.ready&&draws>0){
                                                    try{committed=true;publish()}catch(error:RuntimeException){retire();failCurrent()}
                                                }
                                            }
                                        }
                                    }
                                }
                                commitCallback=callback;commitObserver=observer;commitPendingSince=now
                                observer.registerFrameCommitCallback(callback)
                            }
                            view.invalidate();touchRoot.postInvalidateOnAnimation()
                            main.postDelayed(this,100L)
                        }catch(error:RuntimeException){
                            android.util.Log.w("PitwallOverlayPerf","HUD_HWUI_PROOF_FAILED "+proofState(),error)
                            retire();failCurrent()
                        }
                    }
                }
                proofRetry=retry;main.post(retry)
                val timeout=Runnable{
                    if(epoch==generation&&host===actual&&!published){
                        android.util.Log.w("PitwallOverlayPerf","HUD_HWUI_FIRST_COMMIT_TIMEOUT "+proofState()+" painterReady="+proof.ready+" childAttached="+view.isAttachedToWindow+" hardware="+view.isHardwareAccelerated)
                        retire();failCurrent()
                    }
                }
                proofTimeout=timeout;main.postDelayed(timeout,10_000L)
            }
            w=width;h=height
        } catch(error:RuntimeException) {
            android.util.Log.w("PitwallOverlayPerf","HUD_PANEL_SURFACE_FALLBACK",error)
            retire();failCurrent()
        }
    }
    fun releaseHost(){if(released)return;released=true;holder.removeCallback(this);retire()}
    override fun surfaceDestroyed(holder:SurfaceHolder)=retire()
    override fun onDetachedFromWindow() {retire();super.onDetachedFromWindow()}
    private fun failCurrent(){
        val generation=epoch
        post{if(generation==epoch&&isAttachedToWindow)failed()}
    }
    private fun retire() {
        ++epoch
        cancelProof()
        committed=false
        if(published){published=false;onPresentationChanged(false)}
        packageAttached=false
        val child=layer.also{layer=null}
        if(child!=null&&child.isValid)try{SurfaceControl.Transaction().use{it.setVisibility(child,false).reparent(child,null).apply()}}catch(error:RuntimeException){android.util.Log.w("PitwallOverlayPerf","HUD_HWUI_DETACH_FAILED",error)}
        if(quarantined)return
        val old=host
        val view=embedded
        var safe=true
        try{view?.disposeComposition()}catch(error:RuntimeException){
            safe=false;android.util.Log.w("PitwallOverlayPerf","HUD_HWUI_COMPOSITION_RETIRE_FAILED",error)
        }
        try{old?.release()}catch(error:RuntimeException){
            safe=false;android.util.Log.w("PitwallOverlayPerf","HUD_HWUI_HOST_RETIRE_FAILED",error)
        }
        w=0;h=0;draws=0
        if(safe){
            host=null;embedded=null
            if(admitted){admitted=false;HudRawSurfaceAdmission.release()}
        }else{
            quarantined=true
            if(admitted)HudRawSurfaceAdmission.quarantine(this)
            app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailure()
        }
    }
}

@Composable
internal fun HudPanelSurface(modifier:Modifier=Modifier,enabled:Boolean,
    content:@Composable ()->Unit) {
    HudPanelSurfaceWithEvidence(modifier,enabled,{}, {},content=content)
}

@Composable
internal fun HudPanelSurfaceWithEvidence(modifier:Modifier=Modifier,enabled:Boolean,
    onPresented:(Boolean)->Unit,onFailure:()->Unit,requiredRoles:Set<String> = emptySet(),onInteractionFinished:()->Unit={},content:@Composable ()->Unit) {
    val latestPresented=rememberUpdatedState(onPresented)
    val latestFailure=rememberUpdatedState(onFailure)
    val latestInteraction=rememberUpdatedState(onInteractionFinished)
    var fallback by remember(enabled) {mutableStateOf(false)}
    var presented by remember(enabled) {mutableStateOf(false)}
    if(!enabled || fallback) Box(modifier) {content()}
    else {
        val parent=rememberCompositionContext()
        val latest=rememberUpdatedState(content)
        Box(modifier){
            if(!presented)Box(Modifier.fillMaxSize()){content()}
            AndroidView(factory={HudPanelSurfaceView(it,parent,{latest.value()},requiredRoles) {presented=false;fallback=true;latestFailure.value()}},
                modifier=Modifier.fillMaxSize(),onRelease={it.releaseHost()},update={
                    it.onPresentationChanged={presented=it;latestPresented.value(it)}
                    it.onInteractionFinished={latestInteraction.value()}
                })
        }
    }
}
