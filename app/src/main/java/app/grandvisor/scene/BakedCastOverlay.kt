package app.grandvisor.scene

import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.RenderNode
import android.view.Surface
import app.grandvisor.BuildConfig
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.roundToInt

/** The same normalized video transform used by the two Viewer graphics layers. */
internal data class BakedCastVideoPlacement(val left: Float, val top: Float, val scale: Float) {
    companion object {
        fun viewer(sideScale: Float, feedScale: Float, upwardShiftFraction: Float) =
            BakedCastVideoPlacement(
                sideScale * (1f - feedScale) / 2f,
                (1f - sideScale) / 2f + sideScale * (1f - feedScale - upwardShiftFraction),
                sideScale * feedScale,
            )
    }
}

/** Immutable version vector for a fully owned, explicitly versioned clear scene.
 * Child entries must cover the entire transitive subtree, in painter order.
 * Unknown or unversioned subtrees never authorize reuse. */
internal data class BakedOverlayRevision(val root:Long,val descendants:List<Long>)

/** Draw the same native display list in the viewer and on the encoder's overlay Surface. */
internal class BakedCastOverlay(
    val placement: () -> BakedCastVideoPlacement,
    val backgroundArgb: Int,
    // A root RenderNode may reference independently changing child layers.
    // Enable only for an explicitly owned immutable/simple overlay proof.
    private val exactRevisionReuse: Boolean = false,
    private val transitiveRevision: (() -> List<Long>?)? = null,
    private val viewerRevisions:BakedViewerRevisions?=null,
) {
    private val content = RenderNode("PitwallCastViewerLayers")
    private var revision = 0L
    private var recorded = false
    private var actualRecordings = 0L
    internal fun recordingCountForProof():Long { check(BuildConfig.DEBUG); return actualRecordings }
    private val proofRejected=mutableStateOf(false)
    private val captureWake=androidx.compose.runtime.mutableLongStateOf(0L)
    private var lastWake=0L
    private var observedWake=0L
    // Outstanding invalidation is sufficient until the actual root draw
    // observes it. Keep bounded frame retry without repeated state writes.
    internal fun requestRecording(){if(lastWake==observedWake)captureWake.longValue=++lastWake}
    private class ProofRecordingRejected:RuntimeException()
    internal fun rejectRecordingForProof(value:Boolean){check(BuildConfig.DEBUG);proofRejected.value=value}
    private data class SealedPicture(val width:Int,val height:Int,val children:List<Long>)
    private var lastSealed:SealedPicture?=null
    fun reusableRevision(): BakedOverlayRevision? {
        if ((!exactRevisionReuse && viewerRevisions==null) || !hasRecordedFrame()) return null
        // Root-only reuse is reserved for the direct immutable fixture. A
        // supplied provider returning null means incomplete child coverage.
        val descendants = if (viewerRevisions != null) {
            val sealed = viewerRevisions.revision()
            if (sealed == null) {
                if (viewerRevisions.canReseal()) requestRecording()
                return null
            }
            sealed
        }
            else transitiveRevision?.let { it() ?: return null } ?: emptyList()
        if(descendants.size>MAX_BAKED_VISUAL_OWNERS+1) return null
        return BakedOverlayRevision(revision,descendants.toList())
    }

    fun record(scope: ContentDrawScope, showOnSender: Boolean = true) {
        observedWake=captureWake.longValue
        viewerRevisions?.observeRootWake()
        val context = scope.drawContext
        val display = context.canvas
        val width = scope.size.width.roundToInt()
        val height = scope.size.height.roundToInt()
        if (width <= 0 || height <= 0 || !display.nativeCanvas.isHardwareAccelerated) {
            clear()
            if (showOnSender) scope.drawContent()
            return
        }
        recorded = false
        viewerRevisions?.invalidate()
        try {
            content.setPosition(0, 0, width, height)
            val recording = content.beginRecording(width, height)
            try {
                context.canvas = Canvas(recording)
                scope.drawContent()
                if(BuildConfig.DEBUG&&proofRejected.value)throw ProofRecordingRejected()
            } finally {
                context.canvas = display
                content.endRecording()
            }
            recorded = true
            if(BuildConfig.DEBUG)actualRecordings++
            viewerRevisions?.recorded()
            val next=viewerRevisions?.revision()?.let{SealedPicture(width,height,it.toList())}
            // Direct fixture revisions still advance on every recording.
            // A certified actual scene may reuse only the same complete vector.
            if(next==null||next!=lastSealed)revision++
            lastSealed=next
        } catch (failure: Throwable) {
            // An interrupted recording may still have a valid-looking native
            // display list. It is not a complete frame or reusable revision.
            lastSealed=null;revision++
            content.discardDisplayList()
            if(BuildConfig.DEBUG&&failure is ProofRecordingRejected)return
            throw failure
        }
        if (showOnSender) display.nativeCanvas.drawRenderNode(content)
    }

    /** Main thread only; readiness is the real RenderNode list, not an animation timer. */
    fun hasRecordedFrame(): Boolean = recorded && content.hasDisplayList() && content.width > 0 && content.height > 0

    internal fun captureReadiness(): String = "recorded=${hasRecordedFrame()} descendantsReady=${viewerRevisions?.captureReady()} revisionReady=${reusableRevision()!=null} owners=${viewerRevisions?.diagnostic()}"

    /** Main thread only. Clear the entire buffer, then post one transparent overlay. */
    fun submit(surface: Surface, width: Int, height: Int): Boolean {
        if (!hasRecordedFrame()||viewerRevisions?.captureReady()==false) return false
        val canvas = surface.lockHardwareCanvas()
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            canvas.scale(width.toFloat() / content.width, height.toFloat() / content.height)
            canvas.drawRenderNode(content)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
        return true
    }

    fun clear() { recorded = false; viewerRevisions?.invalidate(); lastSealed=null; revision++; content.discardDisplayList() }
}

@Composable
internal fun Modifier.recordBakedCastOverlay(overlay: BakedCastOverlay?, showOnSender: Boolean = true): Modifier {
    if (overlay == null) return this
    DisposableEffect(overlay) { onDispose { overlay.clear() } }
    return drawWithContent { overlay.record(this, showOnSender) }
}
