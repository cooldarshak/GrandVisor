package app.grandvisor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.RenderNode
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val OVERLAY_SPRITE_BYTE_BUDGET = 4L * 1024 * 1024
internal const val OVERLAY_MAX_PLACEMENTS = 1024
private val nextOverlayAssetId = java.util.concurrent.atomic.AtomicLong()

internal enum class OverlayRendererMode(val label: String) {
    COMPOSE("Existing Compose (control)"),
    NATIVE("Native View + RenderNode (experimental)"),
    GLES("OpenGL ES render thread (experimental)");
    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.name == value } ?: COMPOSE
    }
}

/** Identical DrawScope commands for both candidates. Overlay only, no video. */
internal class OverlaySpriteAsset private constructor(
    val width: Int, val height: Int,
    private val density: Density, private val direction: LayoutDirection,
    private val groupOpacity:Float,
    private val painter: DrawScope.() -> Unit,
) {
    constructor(width:Int,height:Int,density:Density,direction:LayoutDirection,painter:DrawScope.()->Unit):
        this(width,height,density,direction,1f,painter)
    companion object {
        /** Only the bounded Pit-circle visual group uses this path. */
        fun grouped(width:Int,height:Int,density:Density,direction:LayoutDirection,opacity:Float,painter:DrawScope.()->Unit)=
            OverlaySpriteAsset(width,height,density,direction,opacity,painter)
    }
    init { require(width in 1..1024 && height in 1..1024);require(groupOpacity.isFinite()&&groupOpacity in 0f..1f) }
    val bytes: Long get() = width.toLong() * height * 4L
    val damageId: Long = nextOverlayAssetId.incrementAndGet()
    var fineTowerRegion=false
        private set
    fun markFineTowerRegion() {fineTowerRegion=true}
    private var towerRegion:Int?=null
    val isTowerAsset get()=towerRegion!=null
    fun markTowerRegion(region:Int) {
        require(region in 0..2 && towerRegion==null)
        towerRegion=region
    }
    /** Submitted RGBA payload, including atlas gutters. Region and backend
     * breakdowns describe the same bytes and must not be summed together. */
    fun recordUpload(backend:PlanA2ActivationEvidence.Metric,payload:Long=bytes) {
        PlanA2ActivationEvidence.record(backend,payload)
        val metric=when(towerRegion) {
            0 -> PlanA2ActivationEvidence.Metric.TOWER_BASE_UPLOAD_BYTES
            1 -> PlanA2ActivationEvidence.Metric.TOWER_SECTOR_UPLOAD_BYTES
            2 -> PlanA2ActivationEvidence.Metric.TOWER_TYRE_UPLOAD_BYTES
            else -> return
        }
        PlanA2ActivationEvidence.record(metric,payload)
    }
    private fun paintContent(canvas:AndroidCanvas){
        CanvasDrawScope().draw(density,direction,Canvas(canvas),Size(width.toFloat(),height.toFloat()),block=painter)
    }
    fun paint(canvas: AndroidCanvas) {
        if(groupOpacity==1f){paintContent(canvas);return}
        val layer=canvas.saveLayerAlpha(0f,0f,width.toFloat(),height.toFloat(),(groupOpacity*255f+0.5f).toInt())
        try{paintContent(canvas)}finally{canvas.restoreToCount(layer)}
    }
    /** Raster already owns an isolated transparent bitmap. Multiply its
     * finished premultiplied pixels in place, without a second bitmap or FBO. */
    fun paintRaster(canvas:AndroidCanvas){
        paintContent(canvas)
        if(groupOpacity!=1f)canvas.drawColor(android.graphics.Color.argb((groupOpacity*255f+0.5f).toInt(),255,255,255),android.graphics.PorterDuff.Mode.DST_IN)
    }
    /** Direct fixtures use the same explicit lease as production. */
    fun rasterLease()=OverlayRasterOwnership.acquire(this)

}
internal data class OverlaySpriteClip(val left:Float,val top:Float,val right:Float,val bottom:Float) {
    init { require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
        right>=left && bottom>=top) }
}
internal open class OverlaySpritePlacement(val asset: OverlaySpriteAsset, open val x: Float, open val y: Float,
    val scaleX: Float = 1f, val scaleY: Float = 1f, val rotationDegrees: Float = 0f,
    val clip:OverlaySpriteClip?=null) {
    fun copy(asset: OverlaySpriteAsset = this.asset, x: Float = this.x, y: Float = this.y,
             scaleX: Float = this.scaleX, scaleY: Float = this.scaleY,
             rotationDegrees: Float = this.rotationDegrees, clip: OverlaySpriteClip? = this.clip) =
        OverlaySpritePlacement(asset, x, y, scaleX, scaleY, rotationDegrees, clip)

    override fun equals(other: Any?): Boolean = this === other || other is OverlaySpritePlacement &&
        asset === other.asset && x.toBits() == other.x.toBits() && y.toBits() == other.y.toBits() &&
        scaleX.toBits() == other.scaleX.toBits() && scaleY.toBits() == other.scaleY.toBits() &&
        rotationDegrees.toBits() == other.rotationDegrees.toBits() && clip == other.clip
    override fun hashCode(): Int {
        var result = asset.hashCode()
        result = 31 * result + x.hashCode()
        result = 31 * result + y.hashCode()
        result = 31 * result + scaleX.hashCode()
        result = 31 * result + scaleY.hashCode()
        result = 31 * result + rotationDegrees.hashCode()
        return 31 * result + (clip?.hashCode() ?: 0)
    }

    fun transform(canvas: AndroidCanvas) {
        canvas.translate(x, y)
        if (rotationDegrees != 0f) canvas.rotate(rotationDegrees)
        if (scaleX != 1f || scaleY != 1f) canvas.scale(scaleX, scaleY)
    }

    /** Clip is specified in panel coordinates, before the sprite transform.
     * Both retained and software fallback must obey the same row viewport. */
    fun draw(canvas: AndroidCanvas, retained: OverlayNativeSpriteCache? = null) {
        val saved = canvas.save()
        try {
            clip?.let { if (!canvas.clipRect(it.left, it.top, it.right, it.bottom)) return }
            transform(canvas)
            if (canvas.isHardwareAccelerated && retained != null)
                canvas.drawRenderNode(retained.node(asset))
            else asset.paint(canvas)
        } finally { canvas.restoreToCount(saved) }
    }
}
/** One producer owns the frame list until publication and never mutates it afterwards.
 * Identity proves exact asset order and the full admission budget, independent of pose. */
internal class OverlaySpriteTopology private constructor(private val ids: LongArray) {
    private fun matches(sprites: List<OverlaySpritePlacement>): Boolean =
        ids.size == sprites.size && ids.indices.all { ids[it] == sprites[it].asset.damageId }

    class Frames {
        private var previous: OverlaySpriteTopology? = null
        fun snapshot(owned: List<OverlaySpritePlacement>): List<OverlaySpritePlacement> {
            check(owned.size <= OVERLAY_MAX_PLACEMENTS)
            val topology = previous?.takeIf { it.matches(owned) } ?: run {
                val distinct = HashSet<OverlaySpriteAsset>()
                var bytes = 0L
                val ids = LongArray(owned.size) { index ->
                    val asset = owned[index].asset
                    if (distinct.add(asset)) {
                        bytes = Math.addExact(bytes, asset.bytes)
                        check(distinct.size <= 128 && bytes <= OVERLAY_SPRITE_BYTE_BUDGET)
                    }
                    asset.damageId
                }
                OverlaySpriteTopology(ids).also { previous = it }
            }
            return Ordered(owned, topology)
        }
    }

    private class Ordered(private val owned: List<OverlaySpritePlacement>, val topology: OverlaySpriteTopology) :
        AbstractList<OverlaySpritePlacement>(), java.util.RandomAccess {
        val slot = owned as? OverlayPoseSlots.Slot
        override val size get() = owned.size
        override fun get(index: Int) = owned[index]
    }

    companion object {
        fun of(sprites: List<OverlaySpritePlacement>) = (sprites as? Ordered)?.topology
        /** Only the leased map pose slot proves immutable default transform
         * and clip state in addition to exact ordered asset identity. */
        fun translationOnly(sprites: List<OverlaySpritePlacement>):OverlaySpriteTopology? =
            (sprites as? Ordered)?.takeIf{it.slot!=null}?.topology
        fun leasedSlot(sprites: List<*>) = (sprites as? Ordered)?.slot
        fun retain(sprites: List<*>) { (sprites as? Ordered)?.slot?.retain() }
        fun release(sprites: List<*>) { (sprites as? Ordered)?.slot?.release() }
    }
}

internal data class OverlaySpriteFrame(val width: Int, val height: Int, val sprites: List<OverlaySpritePlacement>,
    // Incomplete layout/capture is not an intentional transparent picture.
    val ready: Boolean = true, val stamp:HudFrameStamp?=null,
    // Only the combined raw coordinator declares exact clipped member content.
    val combinedProofRoles: Int = 0)
internal class OverlaySpriteSource(val clock: () -> Long, val build: (Long, Int, Int) -> OverlaySpriteFrame) {
    var leasedBuild: ((OverlayPoseSlots, Long, Int, Int) -> OverlaySpriteFrame?)? = null
    var frameClock: HudMediaClock? = null
        private set
    var hasIndependentMotion = false
        private set
    fun withFrameClock(owner: HudMediaClock?, independentMotion: Boolean = false) = apply {
        frameClock = owner
        hasIndependentMotion = independentMotion
    }
    var contentRevision:()->Long={0L}
        private set
    var mediaTime:(Long)->Long?={null}
        private set
    private fun configured(revision: () -> Long, media: (Long) -> Long?) =
        OverlaySpriteSource(clock, build).also {
            it.contentRevision = revision
            it.mediaTime = media
            it.leasedBuild = leasedBuild
            it.frameClock = frameClock
            it.hasIndependentMotion = hasIndependentMotion
        }
    fun withRevision(read:()->Long) = configured(read, mediaTime)
    fun withMediaTime(read:(Long)->Long?) = configured(contentRevision, read)
}

/** Main-owner exact equality, including ordered transforms and immutable asset identity.
 * Output replacement always resets the gate even if the picture is unchanged. */
internal class OverlayFrameDedup<T : Any>(private val retain: (T) -> Unit = {}, private val release: (T) -> Unit = {}) {
    private var submitted: T? = null
    fun needsSubmission(frame: T): Boolean = submitted != frame
    fun markSubmitted(frame: T) { retain(frame); submitted?.let(release); submitted = frame }
    fun submitIfAccepted(frame:T,submit:()->Boolean):Boolean {
        if(!submit())return false
        markSubmitted(frame)
        return true
    }
    fun invalidate() { submitted?.let(release); submitted = null }
}

/** LazyList layout can transition from empty to row zero at offset zero, or
 * resize without changing that first offset. Track the actual layout owner. */
internal class OverlayLayoutRevision {
    private var owner: Any? = null
    private var revision = 0L
    fun observe(layout: Any): Long {
        if (layout !== owner) { owner = layout; revision++ }
        return revision
    }
}

internal class OverlayLatestFrame<T : Any>(private val discarded:(T)->Unit={}) {
    private val terminal = Any()
    private val latest = AtomicReference<Any?>(null)
    enum class Offer { ACCEPTED_NEW, ACCEPTED_REPLACED, CLOSED }
    fun offer(frame:T):Offer {
        while (true) {
            val previous = latest.get()
            if (previous === terminal) { discarded(frame);return Offer.CLOSED }
            if (latest.compareAndSet(previous, frame)) {
                @Suppress("UNCHECKED_CAST")
                if(previous!=null)discarded(previous as T)
                return if(previous!=null)Offer.ACCEPTED_REPLACED else Offer.ACCEPTED_NEW
            }
        }
    }
    /** Legacy overwrite count; admission-sensitive producers use offer(). */
    fun publish(frame:T):Boolean=offer(frame)==Offer.ACCEPTED_REPLACED
    @Suppress("UNCHECKED_CAST")
    fun take(): T? {
        while (true) {
            val previous = latest.get()
            if (previous == null || previous === terminal) return null
            if (latest.compareAndSet(previous, null)) return previous as T
        }
    }
    fun hasFrame(): Boolean = latest.get().let { it != null && it !== terminal }
    fun clear() { take()?.let(discarded) }
    fun close() {
        val old=latest.getAndSet(terminal)
        @Suppress("UNCHECKED_CAST")
        if(old!=null&&old!==terminal)discarded(old as T)
    }
}

/** Structural changes always bypass motion backpressure. */
internal fun deferOverlayMotion(dirty: Boolean, revised: Boolean, epochChanged: Boolean,
                                workerAvailable: Boolean): Boolean =
    !dirty && !revised && !epochChanged && !workerAvailable

internal class OverlayFrameTicker(private val view: View,
    private val present: (OverlaySpriteFrame) -> Boolean, private val owner: String, private val failure: () -> Unit,
    private val coordinated:Boolean=OverlayAtlasExperiment.coordinated,
    private val recording:Boolean=OverlayAtlasExperiment.recording,
    private val leasedPoses: Boolean = false,
    private val nativeLanes: Boolean = false,
    private val motionAdmission: (() -> Boolean)? = null,
    private val transition: (() -> Unit)? = null,
    private val requestMotionWake:(()->Unit)?=null,
) : Choreographer.FrameCallback {
    private var source: OverlaySpriteSource? = null
    private var attached = false
    private var visible = true
    private var dirty = true
    private var lastTime = Long.MIN_VALUE
    private var lastRevision=Long.MIN_VALUE
    private var lastEpoch=Long.MIN_VALUE
    private var lastFrameNs = Long.MIN_VALUE
    private var unchangedFrames = 0
    private var motionDeferred=false
    private var transitionApplied=false
    private var transitionRevision=Long.MIN_VALUE
    private var transitionEpoch=Long.MIN_VALUE
    private var transitionWidth=0
    private var transitionHeight=0
    private val readiness=HudFrameReadiness()
    private var frameSequence=0L
    private var scheduler:OverlayHudScheduler?=null
    var coordinatedTicks=0L
        private set
    var sharedTicks=0L
        private set
    var deferredMotionFrames=0L
        private set
    private val probe = OverlayPerformanceProbe(owner)
    private val frameAssets = HashSet<OverlaySpriteAsset>(128)
    private val submissions = OverlayFrameDedup<OverlaySpriteFrame>(
        { OverlaySpriteTopology.retain(it.sprites) }, { OverlaySpriteTopology.release(it.sprites) })
    private var poseSlots: OverlayPoseSlots? = null
    private var parkedClock: HudMediaClock? = null
    private val demandWake: () -> Unit = { parkedClock = null; wake() }
    private fun unpark() {
        parkedClock?.unpark(demandWake)
        parkedClock = null
    }
    private fun validate(frame: OverlaySpriteFrame) {
        check(frame.width == view.width && frame.height == view.height)
        check(frame.sprites.size <= OVERLAY_MAX_PLACEMENTS)
        // Only a leased slot with a checked asset topology proves finite
        // translations and default transforms at production time.
        if (OverlaySpriteTopology.translationOnly(frame.sprites) != null) return
        val verified = OverlaySpriteTopology.of(frame.sprites) != null
        var bytes = 0L
        frameAssets.clear()
        try {
            for (sprite in frame.sprites) {
                check(sprite.x.isFinite() && sprite.y.isFinite() &&
                    sprite.scaleX.isFinite() && sprite.scaleX > 0f &&
                    sprite.scaleY.isFinite() && sprite.scaleY > 0f && sprite.rotationDegrees.isFinite())
                if (!verified && frameAssets.add(sprite.asset)) {
                    bytes += sprite.asset.bytes
                    check(frameAssets.size <= 128 && bytes <= OVERLAY_SPRITE_BYTE_BUDGET)
                }
            }
        } finally { frameAssets.clear() }
    }
    fun update(value: OverlaySpriteSource) {
        if (source !== value) { poseSlots?.clearIdle(); source = value; dirty = true; transitionApplied=false;wake() }
    }
    fun attach() {
        if (attached) return
        attached = true; lastFrameNs = Long.MIN_VALUE; readiness.reset()
        if(coordinated) scheduler=OverlayHudScheduler.forView(view)
        invalidateScene()
    }
    fun release(){detach();source=null;frameAssets.clear()}
    fun detach() {
        attached = false
        motionDeferred=false
        transitionApplied=false
        unpark()
        submissions.invalidate()
        poseSlots?.clearIdle()
        scheduler?.cancel(this); scheduler=null
        Choreographer.getInstance().removeFrameCallback(this)
    }
    fun visibilityChanged(shown:Boolean){
        if(visible==shown)return
        visible=shown
        if(!shown){
            unpark()
            scheduler?.cancel(this)
            Choreographer.getInstance().removeFrameCallback(this)
            submissions.invalidate()
            poseSlots?.clearIdle()
            dirty=true
        }else invalidateScene()
    }
    private fun hasDemand()=hudTickerHasDemand(attached,visible,view.isShown,
        view.windowVisibility==View.VISIBLE,view.width,view.height)
    private fun schedule(delayMs:Long) {
        if(!hasDemand())return
        val shared=scheduler
        if(shared!=null) shared.schedule(this,delayMs)
        else {
            val choreographer=Choreographer.getInstance()
            choreographer.removeFrameCallback(this)
            if(delayMs>0L) choreographer.postFrameCallbackDelayed(this,delayMs)
            else choreographer.postFrameCallback(this)
        }
    }
    fun onCoordinatedFrame(frameTimeNanos:Long,shared:Boolean) {
        if(!attached || scheduler==null) return
        coordinatedTicks++
        if(shared) sharedTicks++
        doFrame(frameTimeNanos)
    }
    private fun wake() {
        unpark()
        unchangedFrames = 0
        if (attached) schedule(0L)
    }
    fun invalidateScene() { dirty = true; transitionApplied=false;submissions.invalidate(); wake() }
    fun onMotionAvailable() {
        if(motionDeferred&&attached&&visible){motionDeferred=false;wake()}
    }
    private fun deferMotion() {
        deferredMotionFrames++
        motionDeferred=true
        requestMotionWake?.invoke()
    }
    override fun doFrame(frameTimeNanos: Long) {
        if (!attached||!visible) return
        try {
            val current = source
            // A shared display tick and a local wake can land on one vsync.
            // Structural invalidation still has priority over motion coalescing.
            if (!dirty && frameTimeNanos==lastFrameNs && current?.contentRevision?.invoke()==lastRevision &&
                (current?.frameClock?.epoch?.longValue ?: Long.MIN_VALUE) == lastEpoch &&
                motionAdmission==null && coordinated) return
            if (current != null && view.width > 0 && view.height > 0 && view.isShown &&
                view.windowVisibility == View.VISIBLE) {
                val now = current.frameClock?.beforeProducer(frameTimeNanos) ?: current.clock()
                val revision=current.contentRevision()
                val revised=revision!=lastRevision
                val epoch=current.frameClock?.epoch?.longValue ?: Long.MIN_VALUE
                val epochChanged = epoch != lastEpoch
                if (epochChanged) submissions.invalidate()
                val changedClock=now!=lastTime
                unchangedFrames = if (dirty || revised || changedClock) 0 else (unchangedFrames + 1).coerceAtMost(4)
                if (dirty || revised || epochChanged || (changedClock && isOverlayDrawFrameDue(frameTimeNanos, lastFrameNs))) {
                    val structural = dirty || revised || epochChanged
                    if (motionAdmission != null && deferOverlayMotion(dirty, revised, epochChanged, motionAdmission.invoke())) {
                        deferMotion()
                        return
                    }
                    if (structural && transition != null && (!transitionApplied ||
                        transitionRevision!=revision || transitionEpoch!=epoch ||
                        transitionWidth!=view.width || transitionHeight!=view.height)) {
                        transition.invoke()
                        transitionApplied=true;transitionRevision=revision;transitionEpoch=epoch
                        transitionWidth=view.width;transitionHeight=view.height
                        // An identical queued frame may have been retired with the old owner.
                        submissions.invalidate()
                    }
                    val sampled=probe.wantsSample()
                    val start = if(sampled)System.nanoTime()else 0L
                    val builder = if (leasedPoses) current.leasedBuild else null
                    val frame = if (builder == null) current.build(now, view.width, view.height)
                        else builder(poseSlots ?: OverlayPoseSlots(nativeLanes).also { poseSlots = it }, now, view.width, view.height)
                            ?: if(structural||motionAdmission==null)current.build(now,view.width,view.height)
                            else {deferMotion();return}
                    try {
                        // A builder may trigger a re-entrant source or timeline update.
                        // Do not let the retired frame consume that new dirty state.
                        if (!attached || !visible || source !== current ||
                            (current.frameClock?.epoch?.longValue ?: Long.MIN_VALUE) != epoch) {
                            dirty = true
                            return
                        }
                        // Exact dedup still checks ordered immutable placements;
                        // validate only frames that can actually enter a producer.
                        if (!readiness.observe(frame.ready, android.os.SystemClock.uptimeMillis())) {
                            // Never post a transparent replacement for an incomplete scene.
                            // Keep the last successful frame and retry even at a paused clock.
                            dirty = true
                            unchangedFrames = 4
                            return
                        }
                        val changed = submissions.needsSubmission(frame)
                        val mediaTime=if(changed&&(recording||sampled))current.mediaTime(now)else null
                        if (changed) {
                            validate(frame)
                            val stamped=if(recording)
                                frame.copy(stamp=HudFrameStamp(++frameSequence,now,revision,mediaTime)) else frame
                            if(!submissions.submitIfAccepted(frame){present(stamped)}) {
                                // No false dedup acceptance or clock progress.
                                // Structural readiness still bypasses motion admission.
                                if(structural)dirty=true
                                else if(motionAdmission!=null)deferMotion()
                                return
                            }
                        }
                        motionDeferred=false
                        if(sampled)probe.record(System.nanoTime() - start, frame.sprites.size, if (changed) 1 else 0, mediaTimeMs=mediaTime)
                        lastTime = now;lastRevision=revision;lastEpoch=epoch; lastFrameNs = frameTimeNanos; dirty = false
                    } finally { OverlaySpriteTopology.release(frame.sprites) }
                }
            } else {
                // Visibility/zero-size transitions invalidate the last picture.
                // A stationary playhead must redraw once when visible again.
                if (!dirty) submissions.invalidate()
                dirty = true
                readiness.reset()
                unchangedFrames = 4
            }
        } catch (error: Exception) {
            Log.w("PitwallOverlayPerf", "OVERLAY_SCENE_FAILED owner=$owner", error)
            detach(); failure()
        } finally {
            if (hasDemand()) {
                val current = source
                val clock = current?.frameClock
                if (clock != null && clock.paused && current.hasIndependentMotion == false &&
                    unchangedFrames >= 4 && !dirty) {
                    parkedClock = clock
                    clock.park(demandWake)
                } else {
                    val delay=overlayProducerRearmDelayMs(frameTimeNanos,lastFrameNs,
                        System.nanoTime(),unchangedFrames,dirty)
                    // Worker drain wakes a deferred motion frame; bounded
                    // fallback recheck still observes structural revisions.
                    val sampleDelay=if (!dirty && !motionDeferred && clock!=null)
                        clock.producerRearm(frameTimeNanos,current.hasIndependentMotion) else 0L
                    schedule(if(motionDeferred)maxOf(16L,delay)else maxOf(delay,sampleDelay))
                }
            }
        }
    }
}

/** Bounded retained native lists. Pure translation never rerecords. */
internal class OverlayNativeSpriteCache {
    private data class Entry(val node: RenderNode, val bytes: Long)
    private val nodes = LinkedHashMap<Long, Entry>(128, .75f, true)
    private var bytes = 0L
    var recordings = 0L
        private set
    fun node(asset: OverlaySpriteAsset): RenderNode {
        val node = nodes[asset.damageId]?.node ?: run {
            check(asset.bytes in 1..OVERLAY_SPRITE_BYTE_BUDGET)
            while (nodes.size >= 128 || asset.bytes > OVERLAY_SPRITE_BYTE_BUDGET - bytes) {
                val iter = nodes.entries.iterator()
                val entry = iter.next()
                bytes -= entry.value.bytes
                entry.value.node.discardDisplayList()
                iter.remove()
            }
            RenderNode("PitwallMarker").also {
                it.setPosition(0, 0, asset.width, asset.height)
                nodes[asset.damageId] = Entry(it, asset.bytes); bytes += asset.bytes
            }
        }
        if (!node.hasDisplayList()) {
            val canvas = node.beginRecording(asset.width, asset.height)
            try {
                try { asset.paint(canvas) } finally { node.endRecording() }
            } catch (failure: Throwable) {
                nodes.remove(asset.damageId)
                bytes -= asset.bytes
                node.discardDisplayList()
                throw failure
            }
            recordings++
        }
        return node
    }
    fun clear() {
        nodes.values.forEach { it.node.discardDisplayList() }
        nodes.clear(); bytes = 0
    }
}

internal class OverlayNativeMarkerView(context: Context, private val role: String = "map", internal val retainSprites:Boolean, private val failed: () -> Unit,
    coordinated:Boolean=OverlayAtlasExperiment.coordinated,recording:Boolean=OverlayAtlasExperiment.recording,
    private val firstDraw:(Boolean)->Unit={},private val onInvalidated:()->Unit={}) : View(context) {
    constructor(context:Context,role:String="map",failed:()->Unit):this(context,role,true,failed)
    private var drew=false
    private val retained = if(retainSprites) OverlayNativeSpriteCache() else null
    private var frame: OverlaySpriteFrame? = null
    private val ticker = OverlayFrameTicker(this, { frame = it; invalidate();true }, "$role-native-sample", failed,coordinated,recording)
    private val probe = OverlayPerformanceProbe(if(retainSprites)"$role-native-record-replay" else "$role-native-direct-draw")
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; isFocusable = false }
    fun update(source: OverlaySpriteSource) = ticker.update(source)
    fun release(){ticker.release();retained?.clear();frame=null}
    override fun onAttachedToWindow() { super.onAttachedToWindow(); drew=false; ticker.attach() }
    override fun onVisibilityAggregated(isVisible:Boolean){
        super.onVisibilityAggregated(isVisible)
        ticker.visibilityChanged(isVisible)
        if(!isVisible){retained?.clear();frame=null}
    }
    override fun onDetachedFromWindow() {
        ticker.detach(); retained?.clear(); frame = null; drew=false;onInvalidated();super.onDetachedFromWindow()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh);frame=null;drew=false;onInvalidated();invalidate();ticker.invalidateScene()
    }
    override fun onDraw(canvas: AndroidCanvas) {
        val current = frame ?: return
        val sampled=probe.wantsSample()
        val start = if(sampled)System.nanoTime()else 0L
        val before = if(sampled)retained?.recordings?:0L else 0L
        try {
            for (sprite in current.sprites) sprite.draw(canvas, retained)
            if(!drew && current.sprites.isNotEmpty()){drew=true;firstDraw(canvas.isHardwareAccelerated)}
            if(sampled)probe.record(System.nanoTime() - start, current.sprites.size,
                ((retained?.recordings ?: 0L) - before).toInt(), mediaTimeMs=current.stamp?.mediaTimeMs)
        } catch (error: Exception) {
            Log.w("PitwallOverlayPerf", "OVERLAY_NATIVE_FAILED " + error.javaClass.simpleName)
            ticker.detach()
            post { failed() }
        }
    }
}

/** Transparent overlay-only TextureView. No decoder ownership or video readback. */
internal class OverlayGlMarkerView(context: Context, private val role: String = "map",
    private val atlasRequested: Boolean = OverlayAtlasExperiment.requested,
    private val instancingRequested: Boolean = OverlayAtlasExperiment.instancing,
    private val damageRequested: Boolean = OverlayAtlasExperiment.damage,
    private val swappyRequested:Boolean=OverlayAtlasExperiment.swappy,
    coordinated:Boolean=OverlayAtlasExperiment.coordinated,
    private val recording:Boolean=OverlayAtlasExperiment.recording,
    private val hintRequested:Boolean?=null,
    private val motionAdmissionRequested: Boolean = OverlayAtlasExperiment.motionAdmission,
    private val nativeHudRequested:Boolean=false,
    private val firstEffective:((Boolean,Boolean,Boolean,Boolean,Boolean,Boolean,Boolean)->Unit)?=null,
    private val onInvalidated:()->Unit={},
    private val onTexturePresented:((Boolean)->Unit)?=null,
    private val failed: () -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var worker: OverlayGlWorker? = null
    private var activeSurface: SurfaceTexture? = null
    private var surfaceEpoch = 0L
    private var texturePresented=false
    private var released=false
    private var currentSource: OverlaySpriteSource? = null
    // A skipped pre-swap draw must not interfere with partial-damage bookkeeping.
    private val motionAdmissionEnabled = motionAdmissionRequested && !damageRequested
    private val ticker = OverlayFrameTicker(this, { frame ->
        worker?.submit(frame)==true
    }, "$role-gl-sample-submit", failed,coordinated,recording,leasedPoses=true,nativeLanes=nativeHudRequested,
        motionAdmission = if (motionAdmissionEnabled) ({ worker?.canAcceptMotion() == true }) else null,
        transition = if (motionAdmissionEnabled) ({ worker?.advanceGeneration() }) else null,
        requestMotionWake=if(motionAdmissionEnabled)({worker?.requestMotionWake()})else null)
    init {
        isOpaque = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        surfaceTextureListener = this
    }
    fun update(source: OverlaySpriteSource) {
        if (motionAdmissionEnabled && currentSource !== source) worker?.advanceGeneration()
        currentSource = source
        ticker.update(source)
    }
    // The framework destruction callback, not onRelease, transfers SurfaceTexture
    // ownership to EGL retirement. Release only the source closure here.
    fun release(){
        if(recording && motionAdmissionRequested) Log.i("PitwallOverlayPerf",
            "MOTION_ADMISSION role=$role active=$motionAdmissionEnabled deferred=${ticker.deferredMotionFrames} " +
                "requestedGeneration=${worker?.requestedGeneration()} acknowledgedGeneration=${worker?.acknowledgedGeneration()}")
        released=true;currentSource=null;ticker.release()
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if(released)return
        ticker.attach()
        if(activeSurface!=null){
            if(worker?.hasFailed()==true){
                Log.w("PitwallOverlayPerf","PLAN_J_GL_REATTACH_FAILED role=$role epoch=$surfaceEpoch")
                failed();return
            }
            texturePresented=false;onTexturePresented?.invoke(false);onInvalidated()
            worker?.requestEffectiveProof();ticker.invalidateScene()
        }else if(isAvailable && width>0 && height>0){
            surfaceTexture?.let{onSurfaceTextureAvailable(it,width,height)}
        }
    }
    override fun onDetachedFromWindow() {
        if (motionAdmissionEnabled) worker?.advanceGeneration()
        ticker.detach();worker?.trimHidden();super.onDetachedFromWindow()
    }
    override fun onVisibilityAggregated(isVisible:Boolean){
        super.onVisibilityAggregated(isVisible)
        ticker.visibilityChanged(isVisible)
        if(!isVisible){if(motionAdmissionEnabled)worker?.advanceGeneration();worker?.trimHidden()}
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        // A zero-size pause has no polling ticker. The real layout callback
        // explicitly wakes a newly usable surface even at a stationary clock.
        if(w>0&&h>0&&(oldw<=0||oldh<=0))ticker.invalidateScene()
    }
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (released || width<=0 || height<=0 || activeSurface === surface) return
        // Do not overwrite an owner whose SurfaceTexture has not reached
        // its destruction callback. An unexpected overlap falls back.
        if (activeSurface != null) { failed(); return }
        val epoch = ++surfaceEpoch
        val activity=if(swappyRequested)HudSwappy.activity(context)else null
        val window=if(activity!=null)android.view.Surface(surface)else null
        try {
            worker = OverlayGlWorker(context.applicationContext, window?:surface, role, atlasRequested, instancingRequested, damageRequested,
                releaseTarget={try{window?.release()}finally{surface.release()}},swappyActivity=activity,
                recording=recording,hintRequested=hintRequested,motionAdmission=motionAdmissionEnabled,nativeHudRequested=nativeHudRequested,
                motionAvailable=if(motionAdmissionEnabled)({if(surfaceEpoch==epoch&&!released)ticker.onMotionAvailable()})else null,
                firstEffective=firstEffective?.let{notify->{a:Boolean,i:Boolean,d:Boolean,s:Boolean,h:Boolean,f:Boolean,rust:Boolean->
                    if(!released && surfaceEpoch==epoch && activeSurface===surface && isAttachedToWindow)notify(a,i,d,s,h,f,rust)
                }},
                failed={ if(!released && surfaceEpoch==epoch && activeSurface===surface && isAttachedToWindow) failed() })
            activeSurface = surface
            if(recording)Log.i("PitwallOverlayPerf","PLAN_J_GL_SURFACE role=$role epoch=$epoch size=${width}x$height")
            ticker.invalidateScene()
        } catch (error: RuntimeException) {
            window?.release()
            Log.w("PitwallOverlayPerf","PLAN_J_GL_WORKER_START_FAILED role=$role epoch=$epoch",error)
            if (surfaceEpoch == epoch && !released) failed()
        }
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if(released || width<=0 || height<=0)return
        if(activeSurface==null){onSurfaceTextureAvailable(surface,width,height);return}
        if(activeSurface===surface){
            if(motionAdmissionEnabled)worker?.advanceGeneration()
            texturePresented=false;onTexturePresented?.invoke(false);onInvalidated()
            worker?.requestEffectiveProof()
            if(recording)Log.i("PitwallOverlayPerf","PLAN_J_GL_RESIZE role=$role epoch=$surfaceEpoch size=${width}x$height")
            ticker.invalidateScene()
        }
    }
    internal val proofRole:String get()=role
    fun atlasProof(): OverlayAtlasProof = (worker?.atlasProof() ?: OverlayAtlasProof()).copy(
        coordinatedTicks=ticker.coordinatedTicks,sharedTicks=ticker.sharedTicks)
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture){
        if(!released&&isAttachedToWindow&&activeSurface===surface&&!texturePresented){
            texturePresented=true;onTexturePresented?.invoke(true)
            if(recording)Log.i("PitwallOverlayPerf","PLAN_J_GL_TEXTURE_ACQUIRED role=$role epoch=$surfaceEpoch")
        }
    }
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (activeSurface !== surface) return true
        ++surfaceEpoch
        activeSurface = null
        texturePresented=false;onTexturePresented?.invoke(false)
        onInvalidated()
        val active = worker.also { worker = null } ?: return true
        // EGL retirement owns the SurfaceTexture release. No stale failure
        // from this worker may replace the new generation's renderer.
        active.close()
        ticker.invalidateScene()
        return false
    }
}

/** Active and retiring worker slots include targets that never initialized EGL.
 * Failed retirement retains the owner strongly, bounded by the same admission. */
internal object HudWorkerAdmission {
    private const val MAX=4
    private var active=0
    private val quarantined=ArrayList<Any>(MAX)
    @Synchronized fun acquire(){check(active<MAX){"HUD worker budget exhausted"};active++}
    @Synchronized fun release(){check(active>0);active--}
    @Synchronized fun quarantine(owner:Any){check(quarantined.size<MAX);quarantined.add(owner)}
    @Synchronized fun count()=active
    @Synchronized fun fields()=" hudWorkers=$active hudQuarantinedWorkers=${quarantined.size}"
}

/** Activation bits belong to a single surface proof revision and motion
 * generation. An earlier successful swap cannot prove a newly sized or
 * reattached texture. Some optional capabilities (damage, ADPF) need
 * several frames to become observable, so accumulate only within this owner. */
internal class OverlayEffectiveProofAccumulator {
    private var revision=Long.MIN_VALUE
    private var generation=Long.MIN_VALUE
    private var observed=-1
    fun observe(revision:Long,generation:Long,flags:Int):Int? {
        if(this.revision!=revision||this.generation!=generation){
            this.revision=revision;this.generation=generation;observed=-1
        }
        val next=flags or observed.coerceAtLeast(0)
        if(next==observed)return null
        observed=next
        return next
    }
}

/** Diagnostic-only evidence from each actual non-empty successful GLES
 * swap, not from the cumulative status text. Primitive storage is bounded;
 * no logging, allocation or clock sampling on ordinary playback. */
internal object OverlayRendererProofWindows {
    const val ATLAS=1
    const val INSTANCING=2
    const val FINE=32
    const val RUST_HUD=128
    const val FEATURE_MASK=ATLAS or INSTANCING or FINE or RUST_HUD
    private const val STALE=64
    private val owners=java.util.concurrent.atomic.AtomicLong()
    fun ownerId():Long=owners.incrementAndGet()
    const val COMBINED_MAP = 1
    const val COMBINED_TOWER = 2
    enum class Role { MAP,TOWER }
    fun role(name:String):Role?=when(name){
        "map","track","edge","track-full-raw","edge-full-raw","pit-full-raw"->Role.MAP
        "tower","tower-full-raw"->Role.TOWER
        else->null
    }
    @Volatile private var active:Window?=null
    @Synchronized fun begin():Window {
        check(active==null){"Renderer proof window already active"}
        return Window().also{active=it}
    }
    @Synchronized fun finish(window:Window,startNs:Long,endNs:Long):org.json.JSONObject {
        check(active===window)
        active=null
        return window.evidence(startNs,endNs)
    }
    fun current():Window?=active

    internal class Window(private val capacity:Int=32_768) {
        private class Frames(capacity:Int){
            val time=LongArray(capacity)
            val owner=LongArray(capacity)
            val revision=LongArray(capacity)
            val generation=LongArray(capacity)
            val flags=IntArray(capacity)
            var count=0
            var overflow=false
        }
        private val map=Frames(capacity)
        private val tower=Frames(capacity)
        private var closed=false
        @Synchronized fun record(role:Role,ownerId:Long,revision:Long,generation:Long,flags:Int,
                                 stale:Boolean=false,timeNs:Long=System.nanoTime()){
            if(closed)return
            val values=if(role==Role.MAP)map else tower
            val index=values.count
            if(index==capacity){values.overflow=true;return}
            values.time[index]=timeNs;values.owner[index]=ownerId;values.revision[index]=revision
            values.generation[index]=generation;values.flags[index]=(flags and FEATURE_MASK) or if(stale) STALE else 0
            values.count++
        }
        @Synchronized fun evidence(startNs:Long,endNs:Long):org.json.JSONObject {
            closed=true
            fun summarize(values:Frames):org.json.JSONObject {
                var count=0;var atlas=0;var instancing=0;var fine=0;var native=0;var stale=0
                var first=-1
                var ownerChanged=false
                for(i in 0 until values.count){
                    if(values.time[i]<startNs||values.time[i]>endNs)continue
                    if(first<0)first=i
                    else if(values.owner[i]!=values.owner[first]||values.revision[i]!=values.revision[first]||
                        values.generation[i]!=values.generation[first])ownerChanged=true
                    count++
                    val flags=values.flags[i]
                    if(flags and ATLAS!=0)atlas++
                    if(flags and INSTANCING!=0)instancing++
                    if(flags and FINE!=0)fine++
                    if(flags and RUST_HUD!=0)native++
                    if(flags and STALE!=0)stale++
                }
                return org.json.JSONObject().put("frames",count).put("atlasFrames",atlas)
                    .put("instancedFrames",instancing).put("fineFrames",fine).put("staleFrames",stale)
                    .put("nativeRustFrames",native)
                    .put("ownerId",if(first>=0&&!ownerChanged)values.owner[first] else org.json.JSONObject.NULL)
                    .put("ownerChanged",ownerChanged).put("overflow",values.overflow)
            }
            return org.json.JSONObject().put("scope","NONEMPTY_GLES_SWAPS_NOT_PHYSICAL_PRESENTATION")
                .put("startMonoNs",startNs).put("endMonoNs",endNs)
                .put("map",summarize(map)).put("tower",summarize(tower))
        }
    }
}

internal class OverlayGlWorker(context: Context, private val surface: Any, private val role: String,
    private val atlasRequested: Boolean, private val instancingRequested: Boolean,
    private val damageRequested: Boolean,
    private val releaseTarget: () -> Unit,
    private val firstPresented: () -> Unit = {}, private val swappyActivity:android.app.Activity?=null,
    private val surfaceOwnerThread:HandlerThread?=null,
    private val recording:Boolean=OverlayAtlasExperiment.recording,
    hintRequested:Boolean?=null,
    private val motionAdmission:Boolean=false,
    private val nativeHudRequested:Boolean=false,
    private val firstEffective:((Boolean,Boolean,Boolean,Boolean,Boolean,Boolean,Boolean)->Unit)?=null,
    private val motionAvailable:(()->Unit)?=null,
    private val failed: () -> Unit) {
    private val hint = OverlayWorkHint(context,hintRequested)
    private val thread:HandlerThread = run {
        HudWorkerAdmission.acquire()
        try { surfaceOwnerThread ?: HandlerThread(PlanAThreadCpuSampler.hudThreadName(role,false)).apply { start() } }
        catch(error:RuntimeException){HudWorkerAdmission.release();throw error}
    }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private data class PendingFrame(val generation: Long, val retained: OverlayRasterFrame)
    private val mailbox = OverlayLatestFrame<Any>{ value ->
        (if (value is PendingFrame) value.retained else value as OverlayRasterFrame).close()
    }
    private val generation = OverlayWorkerGeneration()
    private val rasterCache=OverlayRasterFrame.Cache()
    private val submittedRevision=java.util.concurrent.atomic.AtomicLong()
    private val scheduled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val failureReported = AtomicBoolean(false)
    private var gl: OverlayGlSprites? = null
    private var initializationRetirementFailed=false
    @Volatile private var retiredSuccessfully=false
    private var presentedRevision = Long.MIN_VALUE
    private var presentedGeneration = Long.MIN_VALUE
    private val effectiveProof=OverlayEffectiveProofAccumulator()
    private val proofRevision=java.util.concurrent.atomic.AtomicLong()
    private val proofOwnerId=OverlayRendererProofWindows.ownerId()
    private val proofRole=OverlayRendererProofWindows.role(role)
    fun requestEffectiveProof() {
        proofRevision.incrementAndGet()
        mailbox.clear()
    }
    fun hasFailed():Boolean=failureReported.get()
    fun trimHidden(){
        val revision=submittedRevision.get()
        mailbox.clear();rasterCache.trim();OverlayRasterOwnership.trimIdle()
        // A producer may have resumed before this command runs. Never evict
        // its new resources or mutate GL objects from the UI thread.
        handler.post{
            if(!closed.get()&&!failureReported.get()&&submittedRevision.get()==revision){
                try{gl?.trimHidden();OverlayRasterOwnership.trimIdle()}catch(error:Exception){
                    Log.w("PitwallOverlayPerf","HUD_HIDDEN_TRIM_FAILED role=$role",error)
                    if(failureReported.compareAndSet(false,true)){
                        mailbox.close();rasterCache.close();main.post{if(!closed.get())failed()}
                    }
                }
            }
        }
    }
    private val pollPresentation=object:Runnable {
        override fun run(){
            if(closed.get()||failureReported.get())return
            val renderer=gl?:return
            try {
                renderer.pollPresentation()
                proof.set(proof.get()+renderer.takePresentationProof())
                if(renderer.hasPendingPresentation())handler.postDelayed(this,48L)
            } catch (error:Exception) {
                Log.w("PitwallOverlayPerf","HUD_PRESENTATION_POLL_FAILED type=${error.javaClass.simpleName}")
            }
        }
    }
    private val probe = OverlayPerformanceProbe("$role-gl-render-swap")
    private val submitProbe = OverlayPerformanceProbe("$role-gl-render-submit")
    private val swapProbe = OverlayPerformanceProbe("$role-gl-swap")
    private val overwritten = java.util.concurrent.atomic.AtomicLong()
    private val proof = AtomicReference(OverlayAtlasProof())
    fun atlasProof(): OverlayAtlasProof = proof.get()
    fun requestedGeneration(): Long = generation.current()
    fun acknowledgedGeneration(): Long = generation.acknowledged()
    fun canAcceptMotion(): Boolean = !closed.get() && !failureReported.get() && !mailbox.hasFrame()
    private val motionWakeWanted=AtomicBoolean(false)
    fun requestMotionWake(){
        if(motionAvailable==null||closed.get()||failureReported.get())return
        motionWakeWanted.set(true)
        if(!scheduled.get()&&!mailbox.hasFrame())notifyMotionAvailable()
    }
    private fun notifyMotionAvailable(){
        val callback=motionAvailable?:return
        if(!closed.get()&&!failureReported.get()&&motionWakeWanted.compareAndSet(true,false))
            main.post{if(!closed.get()&&!failureReported.get())callback()}
    }
    fun advanceGeneration() {
        generation.request()
        mailbox.clear()
    }
    fun submit(frame: OverlaySpriteFrame):Boolean {
        if (!frame.ready || closed.get() || failureReported.get()) return false
        submittedRevision.incrementAndGet()
        val revision = proofRevision.get()
        val requestedGeneration = generation.current()
        val retained=try { rasterCache.acquire(frame, revision) ?: return false } catch(error:Exception) {
            Log.w("PitwallOverlayPerf","HUD_RASTER_ADMISSION_FAILED",error)
            if(failureReported.compareAndSet(false,true)){mailbox.close();rasterCache.close();main.post{if(!closed.get())failed()}}
            return false
        }
        if (closed.get() || failureReported.get() || proofRevision.get() != revision ||
            motionAdmission && !generation.isCurrent(requestedGeneration)) {
            retained.close()
            return false
        }
        val submitted: Any = if (motionAdmission) PendingFrame(requestedGeneration, retained) else retained
        when(mailbox.offer(submitted)){
            OverlayLatestFrame.Offer.CLOSED->return false
            OverlayLatestFrame.Offer.ACCEPTED_REPLACED->overwritten.incrementAndGet()
            OverlayLatestFrame.Offer.ACCEPTED_NEW->Unit
        }
        return schedule()
    }
    private fun schedule():Boolean {
        if (closed.get() || failureReported.get()) return false
        if (!scheduled.compareAndSet(false, true))return true
        val accepted = handler.post {
            try {
                if (!closed.get()) mailbox.take()?.let { item ->
                    val pending = item as? PendingFrame
                    val raster = pending?.retained ?: item as OverlayRasterFrame
                    raster.use { retained ->
                    // Read the revision carried by this frame. A resize or
                    // reattach cannot use an older viewport as new proof.
                    val revision = retained.surfaceRevision
                    if (proofRevision.get() != revision) return@use
                    if (pending != null && !generation.isCurrent(pending.generation)) return@use
                    val frame=retained.frame
                    val sampleTotal=probe.wantsSample()
                    val sampleSubmit=submitProbe.wantsSample()
                    val sampleSwap=swapProbe.wantsSample()
                    val measureWork=sampleSubmit||hint.requested
                    val start = if(sampleTotal)System.nanoTime()else 0L
                    val renderer = gl ?: OverlayGlSprites(surface, frame.width, frame.height, atlasRequested, instancingRequested, damageRequested,swappyActivity,
                        presentationEligible=surfaceOwnerThread!=null,recording=recording,nativeHudRequested=nativeHudRequested,
                        nativeHudRole=if(role.startsWith("tower"))"tower" else "map").also { gl = it }
                    val countUploads=recording||sampleTotal||sampleSubmit
                    val before = if(countUploads)renderer.uploads else 0L
                    val geometryBefore = if(recording)renderer.geometryUploadBytes else 0L
                    val runsBefore = if(recording)renderer.textureRunBuilds else 0L
                    val incrementalBefore=if(recording)renderer.incrementalUploads else 0L
                    val renderStarted = if(measureWork)System.nanoTime()else 0L
                    val tracing = android.os.Trace.isEnabled()
                    if (tracing) android.os.Trace.beginSection("PitwallOverlayGL.$role.submit")
                    try { renderer.draw(frame, swap = false, retained=retained) } finally {
                        if (tracing) android.os.Trace.endSection()
                    }
                    val work = if(measureWork)System.nanoTime()-renderStarted else 0L
                    if(hint.requested)hint.report(work)
                    val uploads = if(countUploads)(renderer.uploads - before).toInt()else 0
                    if(sampleSubmit)submitProbe.record(work, frame.sprites.size, uploads)
                    val swapStarted = if(sampleSwap)System.nanoTime()else 0L
                    if (tracing) android.os.Trace.beginSection("PitwallOverlayGL.$role.swap")
                    try {
                        if (proofRevision.get() != revision) return@use
                        if (pending != null && !generation.isCurrent(pending.generation)) return@use
                        renderer.swap(frame.stamp)
                        // Runs on the serialized EGL owner after the candidate swap;
                        // this is not proof of physical presentation.
                        if (pending != null && !generation.acknowledge(pending.generation)) return@use
                    } finally {
                        if (tracing) android.os.Trace.endSection()
                    }
                    if(renderer.lastDrawCalls>0) {
                        if(presentedRevision != revision || pending != null && presentedGeneration != pending.generation){
                            presentedRevision = revision
                            if (pending != null) presentedGeneration = pending.generation
                            main.post{if(!closed.get()&&!failureReported.get() && proofRevision.get()==revision &&
                                (pending == null || generation.isCurrent(pending.generation)))firstPresented()}
                        }
                        val notify=firstEffective
                        val proofWindow=OverlayRendererProofWindows.current()
                        if(notify!=null||proofWindow!=null){
                            val flags=(if(renderer.lastUsedAtlas)1 else 0) or
                                (if(renderer.lastUsedInstancing)2 else 0) or
                                (if(renderer.lastUsedDamage)4 else 0) or
                                (if(renderer.lastUsedSwappy)8 else 0) or
                                (if(hint.active)16 else 0) or
                                (if(role=="tower" && frame.sprites.any{it.asset.fineTowerRegion})32 else 0) or
                                (if(renderer.lastUsedNativeHud)OverlayRendererProofWindows.RUST_HUD else 0)
                            val motionGeneration=pending?.generation?:Long.MIN_VALUE
                            val stale=proofRevision.get()!=revision ||
                                (pending!=null&&!generation.isCurrent(pending.generation))
                            if(proofRole!=null)proofWindow?.record(proofRole,proofOwnerId,revision,motionGeneration,flags,stale)
                            else if(role=="combined-full-raw"&&proofWindow!=null){
                                val swapNs=System.nanoTime()
                                if(frame.combinedProofRoles and OverlayRendererProofWindows.COMBINED_MAP!=0)
                                    proofWindow.record(OverlayRendererProofWindows.Role.MAP,proofOwnerId,revision,motionGeneration,flags,stale,swapNs)
                                if(frame.combinedProofRoles and OverlayRendererProofWindows.COMBINED_TOWER!=0)
                                    proofWindow.record(OverlayRendererProofWindows.Role.TOWER,proofOwnerId,revision,motionGeneration,flags,stale,swapNs)
                            }
                            if(notify!=null&&!stale){
                                val next=effectiveProof.observe(revision,motionGeneration,flags)
                                if(next!=null)main.post{if(!closed.get()&&!failureReported.get()&&proofRevision.get()==revision &&
                                    (pending == null || generation.isCurrent(pending.generation)))
                                    notify(next and 1!=0,next and 2!=0,next and 4!=0,next and 8!=0,next and 16!=0,next and 32!=0,next and OverlayRendererProofWindows.RUST_HUD!=0)}
                            }
                        }
                    }
                    // Record only non-empty successfully swapped overlay frames; no per-frame
                    // diagnostic allocation for the production default.
                    if (recording && renderer.lastDrawCalls > 0) {
                        val atlas = renderer.lastUsedAtlas
                        proof.set(proof.get() + OverlayAtlasProof(1L, if (atlas) 1L else 0L,
                            if (atlasRequested && !atlas) 1L else 0L, renderer.lastDrawCalls.toLong(), uploads.toLong(),
                            if(renderer.lastUsedInstancing) 1L else 0L, if(renderer.lastUsedDamage) 1L else 0L,
                            hintedFrames=if(hint.active) 1L else 0L,swappyFrames=if(renderer.lastUsedSwappy)1L else 0L,
                            fineFrames=if(frame.sprites.any{it.asset.fineTowerRegion})1L else 0L,
                            geometryUploadBytes=renderer.geometryUploadBytes-geometryBefore,
                            textureRunBuilds=renderer.textureRunBuilds-runsBefore,
                            splitGeometryFrames=if(renderer.lastSplitGeometry)1L else 0L,
                            incrementalUploads=renderer.incrementalUploads-incrementalBefore,
                            maxWorkerTextureBytes=renderer.peakLogicalTextureBytes,
                            maxWorkerUploadScratchBytes=renderer.peakUploadScratchBytes)+renderer.takeFenceProof()+renderer.takePresentationProof())
                    }
                    if(renderer.hasPendingPresentation()){
                        handler.removeCallbacks(pollPresentation)
                        handler.postDelayed(pollPresentation,48L)
                    }
                    val dropped=overwritten.getAndSet(0)
                    if(sampleSwap)swapProbe.record(System.nanoTime() - swapStarted, frame.sprites.size,
                        dropped.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), mediaTimeMs=frame.stamp?.mediaTimeMs)
                    if(sampleTotal)probe.record(System.nanoTime() - start, frame.sprites.size, uploads)
                } }
            } catch (error: Exception) {
                if(error is HudEglInitializationRetirementFailure) initializationRetirementFailed=true
                Log.w("PitwallOverlayPerf", "GL_OVERLAY_FALLBACK role=$role " + error.javaClass.simpleName,error)
                failureReported.set(true); mailbox.close();rasterCache.close()
                main.post { if (!closed.get()) failed() }
            } finally {
                scheduled.set(false)
                if (mailbox.hasFrame()) schedule()
                else notifyMotionAvailable()
            }
        }
        if (!accepted) {
            scheduled.set(false)
            mailbox.close();rasterCache.close()
            if (!closed.get() && failureReported.compareAndSet(false,true)) {
                main.post { if (!closed.get()) failed() }
            }
        }
        return accepted
    }
    private fun quarantine() {
        app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailure()
        HudWorkerAdmission.quarantine(this)
    }
    /** True only for a verified synchronous owner-thread retirement.
     * Other callers request asynchronous teardown and must not release the target. */
    fun close():Boolean {
        if (!closed.compareAndSet(false, true)) return retiredSuccessfully
        mailbox.close();rasterCache.close()
        val release=Runnable {
            var safe=!initializationRetirementFailed
            handler.removeCallbacks(pollPresentation)
            try {
                if(recording) try {
                    gl?.let{proof.set(proof.get()+it.finishPresentationProof())}
                } catch (error:Exception) {
                    // Diagnostic failure cannot strand an EGL owner. The
                    // renderer independently verifies every release step.
                    Log.w("PitwallOverlayPerf","HUD_PRESENTATION_FINISH_FAILED type=${error.javaClass.simpleName}")
                }
                gl?.close()
            } catch (error: Exception) {
                safe=false
                Log.w("PitwallOverlayPerf", "GL_OVERLAY_CLOSE",error)
            }
            try { hint.close() } catch(error:Exception) {
                safe=false
                Log.w("PitwallOverlayPerf","HUD_HINT_CLOSE_FAILED",error)
            }
            if(safe)try{releaseTarget()}catch(error:Exception){
                safe=false;Log.w("PitwallOverlayPerf","HUD_TARGET_CLOSE_FAILED",error)
            }
            if(safe){
                gl=null;retiredSuccessfully=true
                HudWorkerAdmission.release()
            }else quarantine()
            OverlayRasterOwnership.trimIdle()
            if(surfaceOwnerThread==null)thread.quitSafely()
        }
        if(surfaceOwnerThread!=null && Looper.myLooper()===thread.looper)release.run()
        else if (!handler.post(release)) {
            quarantine()
            Log.w("PitwallOverlayPerf", "GL_OVERLAY_RELEASE_QUEUE_CLOSED")
        }
        return retiredSuccessfully
    }
}

/** A GLES surface may stay available after a native draw fallback. Such a
 * surface must not qualify the requested native owner as active. */
internal fun rustHudActivationMatches(requested:Boolean,flags:Int):Boolean =
    !requested || flags and OverlayRendererProofWindows.RUST_HUD != 0

internal val LocalReplayHud = androidx.compose.runtime.compositionLocalOf { false }

@Composable
internal fun OverlayMarkerHost(mode: OverlayRendererMode, modifier: Modifier,
    source: OverlaySpriteSource, role: String = "map", rawRequired:Boolean=false,
    onRawPresented:(Boolean)->Unit={}, onNativeFailure: () -> Unit) {
    val options=LocalPlanIHudOptions.current
    val scene=LocalPlanJScene.current?.takeIf{role=="track"||role=="edge"||role=="tower"||role=="track-full-raw"||role=="edge-full-raw"||role=="tower-full-raw"}
    val vector=scene?.vector
    val panel=if(role.startsWith("tower"))"tower" else "map"
    val replayHud = ordinaryHudEligible(LocalReplayHud.current,mode,
        vector?.raw ?: OverlayAtlasExperiment.rawSurface,
        vector?.atlas ?: OverlayAtlasExperiment.requested,
        vector?.instancing ?: OverlayAtlasExperiment.instancing,
        vector?.damage ?: OverlayAtlasExperiment.damage,
        vector?.swappy ?: OverlayAtlasExperiment.swappy)
    val nativeHudForPanel = replayHud || if (panel == "tower") vector?.nativeRetainedTowerCandidate == true
        else vector?.nativeRetainedHudCandidate == true
    val rawReason=LocalPlanJRawReason.current
    val rawRequested=vector?.rawFor(panel)==true
    val combined=LocalHudCombinedRaw.current
    if(rawRequired&&combined!=null){HudCombinedRawMember(combined,role,modifier,source,onRawPresented);return}
    val rawAllowed=rawRequested&&rawReason==null&&mode==OverlayRendererMode.GLES&& !LocalHudRawSuppressed.current &&
        (!(if(panel=="map")vector?.fullRawMap==true else vector?.fullRawTower==true)||rawRequired)
    val plain=mode==OverlayRendererMode.NATIVE && (if(role.startsWith("tower"))options.plainTower else options.plainMap)
    if(vector!=null){
        // Separate composition key ensures a failed candidate cannot retain its
        // GL worker or plain/retained native choice when reverting to legacy.
        androidx.compose.runtime.key(scene.generation,vector,mode,plain,rawAllowed,nativeHudForPanel){
            val lease=remember{longArrayOf(0L)}
            androidx.compose.runtime.DisposableEffect(scene,panel){
                lease[0]=scene.attachPanel(panel)
                onDispose{
                    // Re-enable the inline fallback before retiring the raw
                    // lease, including geometry/admission changes where a late
                    // surface callback can no longer own this role.
                    if(rawAllowed)onRawPresented(false)
                    scene.retirePanel(panel,lease[0]);lease[0]=0L
                }
            }
            if(rawAllowed){
                val latestPresented=androidx.compose.runtime.rememberUpdatedState(onRawPresented)
                val observed=remember{intArrayOf(0,0)}
                fun qualify(){
                    if(!scene.ownsPanel(panel,lease[0])||observed[0]==0)return
                    val required=(if(vector.atlas)1 else 0) or (if(vector.instancing)2 else 0) or
                        (if(vector.damage)4 else 0) or (if(vector.swappy)8 else 0) or (if(vector.adpf)16 else 0) or
                        (if(nativeHudForPanel)OverlayRendererProofWindows.RUST_HUD else 0)
                    if(observed[1] and required==required)scene.activate(panel,"RAW_GLES","texture_acquired composition=${if(vector.combinedRaw)"shared_clock_layers" else "panel_layer"} flags="+observed[1]+" full="+rawRequired)
                    else scene.unavailable(panel,"RAW_GL_FLAGS_NOT_OBSERVED")
                }
                // The original raw GL sprite pipeline now presents through a
                // transparent texture participating in the ordinary window.
                // Keep one layer per panel: a single topmost crop cannot
                // preserve arbitrary interleaved video, radio and controls.
                val glReady=remember{booleanArrayOf(false)}
                fun presentIfReady(){
                    if(observed[0]==1&&glReady[0]&&scene.ownsPanel(panel,lease[0])){
                        latestPresented.value(true);qualify()
                    }
                }
                AndroidView(factory={ctx->OverlayGlMarkerView(ctx,role,
                    atlasRequested=vector.atlas,instancingRequested=vector.instancing,
                    damageRequested=vector.damage,swappyRequested=vector.swappy,
                    coordinated=vector.coordinated||vector.combinedRaw,recording=DiagnosticLogs.recording,
                    hintRequested=vector.adpf,firstEffective={a,i,d,s,h,_,_->
                        observed[1]=(if(a)1 else 0) or (if(i)2 else 0) or (if(d)4 else 0) or (if(s)8 else 0) or (if(h)16 else 0)
                        glReady[0]=true;presentIfReady()
                    },onTexturePresented={shown->
                        observed[0]=if(shown)1 else 0
                        if(shown)presentIfReady()else{
                            if(scene.ownsPanel(panel,lease[0])){latestPresented.value(false);scene.invalidatePanel(panel,lease[0])}
                        }
                    },onInvalidated={glReady[0]=false;observed[1]=0;scene.invalidatePanel(panel,lease[0])},
                    failed={if(scene.ownsPanel(panel,lease[0])){latestPresented.value(false);scene.fail(panel,"RAW_TEXTURE_FAILURE",lease[0])}})},
                    modifier=modifier,onRelease={it.release()},update={it.update(source)})
            }else if(mode==OverlayRendererMode.GLES){
                if(rawRequested)androidx.compose.runtime.SideEffect{scene.unavailable(panel,rawReason?:"FULL_RAW_SURFACE_NOT_ADMITTED")}
                val effective=remember{intArrayOf(-1)}
                val acquired=remember{booleanArrayOf(false)}
                fun qualify(){
                    if(!acquired[0]||effective[0]<0||!scene.ownsPanel(panel,lease[0]))return
                    val flags=effective[0]
                    val required=(if(vector.atlas)1 else 0) or (if(vector.instancing)2 else 0) or
                        (if(vector.damage)4 else 0) or (if(vector.swappy)8 else 0) or (if(vector.adpf)16 else 0)
                    if(rawRequested)scene.unavailable(panel,rawReason?:"FULL_RAW_SURFACE_NOT_ADMITTED")
                    else if(flags and required!=required)scene.unavailable(panel,"GL_FLAG_NOT_OBSERVED flags=$flags required=$required")
                    else if(!rustHudActivationMatches(nativeHudForPanel,flags))
                        scene.unavailable(panel,"RUST_HUD_FALLBACK")
                    // PlanJScene owns the platform backend category (GLES).
                    // The exact Rust owner is separately proved by the RUST_HUD
                    // flag and per-swap receipt; it is not a new backend category.
                    else scene.activate(panel,"GLES",
                        "swap_observed atlas=${flags and 1!=0} instancing=${flags and 2!=0} damage=${flags and 4!=0} swappy=${flags and 8!=0} adpf=${flags and 16!=0} motionAdmission=${vector.motionAdmission} fineSprites=${flags and 32!=0} nativeHud=${flags and OverlayRendererProofWindows.RUST_HUD!=0} texture_acquired=true")
                }
                AndroidView(factory={ctx->OverlayGlMarkerView(ctx,role,
                    atlasRequested=vector.atlas,instancingRequested=vector.instancing,
                    damageRequested=vector.damage,swappyRequested=vector.swappy,
                    coordinated=vector.coordinated,recording=DiagnosticLogs.recording,
                    hintRequested=vector.adpf,motionAdmissionRequested=vector.motionAdmission,
                    nativeHudRequested=nativeHudForPanel,firstEffective={a,i,d,s,h,f,rust->
                        effective[0]=(if(a)1 else 0) or (if(i)2 else 0) or (if(d)4 else 0) or (if(s)8 else 0) or (if(h)16 else 0) or (if(f)32 else 0) or (if(rust)OverlayRendererProofWindows.RUST_HUD else 0)
                        qualify()
                    },onTexturePresented={shown->
                        acquired[0]=shown
                        if(shown)qualify()else scene.invalidatePanel(panel,lease[0])
                    },onInvalidated={effective[0]=-1;acquired[0]=false;scene.invalidatePanel(panel,lease[0])},
                    failed={if(scene.ownsPanel(panel,lease[0]))scene.fail(panel,"GL_WORKER_FAILURE",lease[0])})},
                    modifier=modifier,onRelease={it.release()},update={it.update(source)})
            }else{
                AndroidView(factory={ctx->OverlayNativeMarkerView(ctx,role,!plain,
                    failed={if(scene.ownsPanel(panel,lease[0])){scene.fail(panel,"NATIVE_DRAW_FAILURE",lease[0]);onNativeFailure()}}, 
                    coordinated=vector.coordinated,recording=DiagnosticLogs.recording,
                    firstDraw={hw->if(!scene.ownsPanel(panel,lease[0]))Unit
                        else if(!plain&&!hw)scene.unavailable(panel,"NATIVE_RENDER_NODE_UNAVAILABLE")
                        else scene.activate(panel,"NATIVE","draw plain=$plain hardware=$hw")},onInvalidated={scene.invalidatePanel(panel,lease[0])})},
                    modifier=modifier,onRelease={it.release()},update={it.update(source)})
            }
        }
        return
    }
    var glFailed by remember(mode,nativeHudForPanel,role) { mutableStateOf(false) }
    var rawFailed by remember(mode) { mutableStateOf(false) }
    if (mode==OverlayRendererMode.GLES && OverlayAtlasExperiment.rawSurface && !rawFailed) {
        AndroidView(factory={ OverlayRawMarkerView(it,role) {
            if(rawRequired)onNativeFailure() else rawFailed=true
        } },
            modifier=modifier,update={it.onPresentationChanged=onRawPresented;it.update(source)})
    } else if (mode == OverlayRendererMode.GLES && !glFailed) {
        androidx.compose.runtime.key(role,nativeHudForPanel) {
            AndroidView(factory = { OverlayGlMarkerView(it, role, nativeHudRequested=nativeHudForPanel) { glFailed = true } },
                modifier = modifier, onRelease = { it.release() }, update = { it.update(source) })
        }
    } else {
        AndroidView(factory = { OverlayNativeMarkerView(it, role, !plain, onNativeFailure) },
            modifier = modifier, update = { it.update(source) })
    }
}
