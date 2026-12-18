package app.grandvisor

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Counts active and retiring owners, including a stalled driver. */
internal object HudRawSurfaceAdmission {
    private val owners=AtomicInteger()
    fun acquire():Boolean {
        while(true) {
            val n=owners.get()
            if(n>=4) return false
            if(owners.compareAndSet(n,n+1)) return true
        }
    }
    fun release() { check(owners.decrementAndGet()>=0) }
    private val quarantined=ArrayList<Any>(4)
    @Synchronized fun quarantine(owner:Any){check(quarantined.size<4);quarantined.add(owner)}
    fun count()=owners.get()
}

/** API31 public SurfacePackage host. The embedded SurfaceView and EGL worker
 * share a single dedicated Looper: its holder is never used after its
 * surfaceDestroyed callback returns. Main owns only embedding/visibility
 * and can detach a stalled owner without waiting on EGL. No API34-only
 * Surface(SurfaceControl) constructor, hidden API, or video surface access.
 * A windowless root may consume extra buffers; this is a candidate, not HWC proof. */
internal class OverlayRawMarkerView(context:Context,private val role:String,
    private val profile:PlanJProfileRegistry.Vector?=null,
    private val effective:((Boolean,Boolean,Boolean,Boolean,Boolean)->Unit)?=null,
    private val failed:()->Unit):SurfaceView(context),SurfaceHolder.Callback {
    var onPresentationChanged:(Boolean)->Unit={}
    private var owner:HostedHudOwner?=null
    private var epoch=0L
    private var child:SurfaceControl?=null
    private var packageAttached=false
    private var swapped=false
    private var workerReady=false
    private fun publishPresentation(){
        if(!swapped||!packageAttached||presented)return
        if(Build.VERSION.SDK_INT>=34){ // publish committed child
            val layer=child?:return
            if(!layer.isValid)return
            SurfaceControl.Transaction().use{it.setVisibility(layer,true).apply()}
        }
        presented=true;onPresentationChanged(true)
    }
    var presented=false
        private set
    val rawRole:String get()=role
    internal val surfaceGeneration: Long get() = epoch
    private val ticker=OverlayFrameTicker(this,{ frame ->
        val active=owner
        if(workerReady && active!=null && frame.width==active.width && frame.height==active.height) {
            active.submit(frame)
        }else false
    },"$role-raw-sample",failed,profile?.coordinated?:OverlayAtlasExperiment.coordinated,
        if(profile!=null)DiagnosticLogs.recording else OverlayAtlasExperiment.recording)
    init {
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable=false
        holder.addCallback(this)
    }
    fun update(source:OverlaySpriteSource)=ticker.update(source)
    private var released=false
    fun release(){if(released)return;released=true;holder.removeCallback(this);ticker.release();retire()}
    override fun onAttachedToWindow(){super.onAttachedToWindow();if(!released)ticker.attach()}
    override fun onDetachedFromWindow(){ticker.detach();retire();super.onDetachedFromWindow()}
    override fun onVisibilityAggregated(isVisible:Boolean){
        super.onVisibilityAggregated(isVisible)
        ticker.visibilityChanged(isVisible)
        if(!isVisible)owner?.trimHidden()
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        if(w>0&&h>0&&(oldw<=0||oldh<=0))ticker.invalidateScene()
    }
    override fun surfaceCreated(holder:SurfaceHolder)=Unit
    override fun surfaceChanged(holder:SurfaceHolder,format:Int,width:Int,height:Int) {
        if(released||!isAttachedToWindow || width<=0 || height<=0)return
        if(owner?.let{it.width==width && it.height==height}==true)return
        retire()
        val display=display
        val token=hostToken
        if(display==null || token==null || width.toLong()*height>1024L*1024L || !HudRawSurfaceAdmission.acquire()){
            val failedEpoch=epoch
            post{if(epoch==failedEpoch&&isAttachedToWindow)failed()};return
        }
        val generation=++epoch
        try {
            val created=HostedHudOwner(context.applicationContext,display,token,width,height,role,
                profile?.atlas?:OverlayAtlasExperiment.requested,profile?.instancing?:OverlayAtlasExperiment.instancing,
                profile?.damage?:OverlayAtlasExperiment.damage,
                swappyActivity=if(profile?.swappy?:OverlayAtlasExperiment.swappy)HudSwappy.activity(context)else null,
                recording=if(profile!=null)DiagnosticLogs.recording else OverlayAtlasExperiment.recording,
                hintRequested=profile?.adpf,
                effective=effective?.let{notify->{a:Boolean,i:Boolean,d:Boolean,s:Boolean,h:Boolean->
                    if(epoch==generation&&isAttachedToWindow)notify(a,i,d,s,h)
                }},
                attach={pkg ->
                    if(epoch!=generation || owner==null || !isAttachedToWindow)pkg.release()
                    else {
                        var transferred=false
                        try{
                            if(Build.VERSION.SDK_INT>=34){ // acquire public child control
                                val layer=pkg.surfaceControl
                                check(layer.isValid)
                                // Hide before attaching, then publish only when both
                                // embedding and a successful swap belong to this epoch.
                                SurfaceControl.Transaction().use{it.setVisibility(layer,false).apply()}
                                setChildSurfacePackage(pkg)
                                transferred=true
                                child=layer
                            }else{
                                // API31-33: embed first so the hosted window can actually
                                // acquire buffers; keep the Compose fallback until a swap.
                                setChildSurfacePackage(pkg)
                                transferred=true
                            }
                            packageAttached=true
                            publishPresentation()
                        }catch(error:RuntimeException){
                            if(!transferred)pkg.release()
                            retire();failed()
                        }
                    }
                },
                forwardTouch={event->
                    // Child and parent windows are in this process. Deliver the
                    // original gesture in root coordinates, without system injection.
                    if(epoch==generation&&isAttachedToWindow){
                        val root=rootView
                        val own=IntArray(2);val origin=IntArray(2)
                        getLocationOnScreen(own);root.getLocationOnScreen(origin)
                        event.offsetLocation((own[0]-origin[0]).toFloat(),(own[1]-origin[1]).toFloat())
                        root.dispatchTouchEvent(event)
                    }
                },
                ready={if(epoch==generation){workerReady=true;ticker.invalidateScene()}},
                first={if(epoch==generation){
                    try{
                        swapped=true
                        publishPresentation()
                    }catch(error:RuntimeException){retire();failed()}
                }},
                failed={if(epoch==generation){retire();failed()}})
            owner=created
            created.start()
            // A host that never attaches or never produces a nonempty frame
            // must not leave the original painter suppressed forever.
            postDelayed({if(epoch==generation&&!presented){retire();failed()}},10_000L)
        }catch(error:RuntimeException){
            // If creation reached the assigned owner, its Looper still owns
            // retirement. Do not return the admission twice or leak the host.
            if(owner!=null){retire();val failedEpoch=epoch;post{if(epoch==failedEpoch)failed()}}
            else {HudRawSurfaceAdmission.release();post{if(epoch==generation)failed()}}
        }
    }
    override fun surfaceDestroyed(holder:SurfaceHolder)=retire()
    private fun retire(){
        ++epoch
        swapped=false
        workerReady=false
        if(presented){presented=false;onPresentationChanged(false)}
        packageAttached=false
        val old=owner.also{owner=null}
        val layer=child.also{child=null}
        // SurfaceView owns the attached package reference. Only detach its
        // hierarchy here; ViewHost and EGL teardown belong to their Looper.
        if(layer!=null && layer.isValid)try{
            SurfaceControl.Transaction().use{it.setVisibility(layer,false).reparent(layer,null).apply()}
        }catch(error:RuntimeException){android.util.Log.w("PitwallOverlayPerf","HUD_RAW_DETACH_FAILED",error)}
        old?.close()
    }
    fun atlasProof()=(owner?.atlasProof()?:OverlayAtlasProof()).copy(
        coordinatedTicks=ticker.coordinatedTicks,sharedTicks=ticker.sharedTicks)
}

private class HostedHudOwner(private val context:Context,private val display:Display,
    private val token:IBinder,val width:Int,val height:Int,private val role:String,
    private val atlas:Boolean,private val instancing:Boolean,private val damage:Boolean,
    private val swappyActivity:android.app.Activity?,
    private val recording:Boolean,
    private val hintRequested:Boolean?,
    private val effective:((Boolean,Boolean,Boolean,Boolean,Boolean)->Unit)?,
    private val attach:(SurfaceControlViewHost.SurfacePackage)->Unit,
    private val forwardTouch:(android.view.MotionEvent)->Unit,
    private val ready:()->Unit,private val first:()->Unit,private val failed:()->Unit) {
    private val thread=HandlerThread(PlanAThreadCpuSampler.hudThreadName(role,true)).apply{start()}
    private val handler=Handler(thread.looper)
    private val main=Handler(Looper.getMainLooper())
    private val closing=AtomicBoolean(false)
    private var host:SurfaceControlViewHost?=null
    @Volatile private var worker:OverlayGlWorker?=null
    fun start(){
        handler.post {
            if(closing.get())return@post
            try{
                val windowContext=context.createWindowContext(display,WindowManager.LayoutParams.TYPE_APPLICATION,null)
                val actual=SurfaceControlViewHost(windowContext,display,token)
                host=actual
                val view=SurfaceView(windowContext).apply{
                    setZOrderOnTop(true)
                    holder.setFormat(PixelFormat.TRANSLUCENT)
                    isFocusable=false
                    isFocusableInTouchMode=false
                    isClickable=false
                    isLongClickable=false
                    setOnTouchListener{_,event->
                        val copy=android.view.MotionEvent.obtain(event)
                        if(!main.post{try{forwardTouch(copy)}finally{copy.recycle()}})copy.recycle()
                        true
                    }
                    importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    holder.addCallback(object:SurfaceHolder.Callback{
                        override fun surfaceCreated(holder:SurfaceHolder)=Unit
                        override fun surfaceChanged(holder:SurfaceHolder,format:Int,w:Int,h:Int){
                            if(closing.get())return
                            if(worker!=null&&w==width&&h==height&&holder.surface.isValid)return
                            if(!retireWorker()){main.post{failed()};return}
                            if(w!=width || h!=height || !holder.surface.isValid){main.post{failed()};return}
                            try {
                                worker=OverlayGlWorker(context,holder.surface,role,atlas,instancing,damage,
                                    releaseTarget={},firstPresented=first,swappyActivity=swappyActivity,surfaceOwnerThread=thread,
                                    recording=recording,hintRequested=hintRequested,firstEffective=effective?.let{notify->{a,b,c,d,e,_,_->notify(a,b,c,d,e)}},failed=failed)
                                main.post{if(!closing.get())ready()}
                            }catch(error:RuntimeException){
                                android.util.Log.w("PitwallOverlayPerf","HUD_RAW_WORKER_ADMISSION_FAILED",error)
                                main.post{failed()}
                            }
                        }
                        override fun surfaceDestroyed(holder:SurfaceHolder){
                            if(!retireWorker())main.post{failed()}
                        }
                    })
                }
                // Use the public API30 size overload. Raw planes are visual
                // only; interactive layouts are excluded by HudPanelEligibility.
                // Only the public API30 size overload is available on Android 12.
                // Same-process visual planes relay real input to the original
                // host on API31; API33+ supports an empty touch region.
                actual.setView(view,width,height)
                if(Build.VERSION.SDK_INT>=33){
                    view.post{view.rootSurfaceControl?.setTouchableRegion(android.graphics.Region())}
                }
                val pkg=checkNotNull(actual.surfacePackage)
                if(!main.post{if(closing.get())pkg.release()else attach(pkg)})pkg.release()
            }catch(error:RuntimeException){
                android.util.Log.w("PitwallOverlayPerf","HUD_RAW_HOST_FALLBACK",error)
                main.post{failed()}
            }
        }
    }
    private fun retireWorker():Boolean {
        val old=worker?:return true
        if(!old.close())return false
        worker=null
        return true
    }
    fun submit(frame:OverlaySpriteFrame):Boolean=!closing.get()&&worker?.submit(frame)==true
    fun trimHidden(){if(!closing.get())worker?.trimHidden()}
    fun atlasProof()=worker?.atlasProof()?:OverlayAtlasProof()
    fun close(){
        if(!closing.compareAndSet(false,true))return
        if(!handler.post{
            if(!retireWorker()){
                // Retain the host/SurfacePackage and its admission; no new
                // target may replace an unverified EGL owner on this Looper.
                HudRawSurfaceAdmission.quarantine(this)
                return@post
            }
            try{
                host?.release();host=null
                HudRawSurfaceAdmission.release();thread.quitSafely()
            }catch(error:RuntimeException){
                HudRawSurfaceAdmission.quarantine(this)
                app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailure()
                android.util.Log.w("PitwallOverlayPerf","HUD_RAW_HOST_RELEASE_FAILED",error)
            }
        }) {
            // Retain admission for an unverified retiring owner instead of
            // opening unlimited new windows over a stalled/closed Looper.
            HudRawSurfaceAdmission.quarantine(this)
            app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailure()
            android.util.Log.w("PitwallOverlayPerf","HUD_RAW_RELEASE_QUEUE_CLOSED")
        }
    }
}
