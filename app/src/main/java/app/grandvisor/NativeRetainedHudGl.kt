package app.grandvisor

import app.grandvisor.tiled.NativeHotPath
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** GLES2 candidate owned by the existing serialized OverlayGlWorker EGL thread. */
internal class NativeRetainedHudGl(width: Int, height: Int, private val role: String = "map") : AutoCloseable {
    private val packet = ByteBuffer.allocateDirect(MAX_PLACEMENTS * SPRITE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val textureIds = ByteBuffer.allocateDirect(MAX_PLACEMENTS * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val texturePresence = ByteBuffer.allocateDirect(MAX_PLACEMENTS * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val owner = NativeHotPath.createHudGl(width, height)
    private var closed = false
    // JNI requires the exact pixel count. Keep one bounded scratch per EGL
    // owner and drop it on trim and retirement.
    private var fallbackPixels: IntArray? = null
    private var retainedTopology:OverlaySpriteTopology?=null
    private var retainedWidth=0
    private var retainedHeight=0
    private var leasedFrames=0L
    private var poseFrames=0L
    private var fullFrames=0L
    private var poseBytes=0L
    private val uploadedInFrame=HashSet<Long>()
    private val drawTrace = PlanA31OwnerTrace.Owner()
    private var frames = 0L
    private var uploadedAssets = 0L
    private var uploadedBytes = 0L
    private var texturePresenceBatches = 0L
    private var placementPacketBytes = 0L
    private var peakResidentBytes = 0L
    var lastUploads = 0
        private set
    var lastDrawCalls = 0
        private set

    init { check(owner > 0L) { "Native GLES owner unavailable" } }

    fun draw(frame: OverlaySpriteFrame, retained: OverlayRasterFrame): Int =
        PlanA2ActivationEvidence.renderStage("GV.A31.HudFrame") {
        check(!closed && frame.ready && frame.sprites.size <= MAX_PLACEMENTS)
        check(retained.frame === frame)
        lastUploads = 0
        val topology=OverlaySpriteTopology.translationOnly(frame.sprites)
        val draws=PlanA2ActivationEvidence.renderStage("GV.A31.HudPoseAttempt") { tryRetained(frame,topology) }
        if(draws>=0)PlanA2ActivationEvidence.renderStage("GV.A31.HudPoseAccepted") { }
        HudFramePath.draw(draws) {
            PlanA2ActivationEvidence.renderStage("GV.A31.HudFullDraw") { packAndDraw(frame,retained,topology) }
        }
    }

    private fun tryRetained(frame: OverlaySpriteFrame, topology: OverlaySpriteTopology?): Int {
        if(topology!=null&&topology===retainedTopology&&frame.width==retainedWidth&&frame.height==retainedHeight){
            val slot = requireNotNull(OverlaySpriteTopology.leasedSlot(frame.sprites))
            val poses = slot.lanes
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_DRAW_JNI_CALLS)
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_PLACEMENT_PACKET_BYTES,frame.sprites.size*8L)
            val start=PlanA2ActivationEvidence.boundaryStart()
            val draws = if (poses == null) -1 else NativeHotPath.hudGlDrawLanes(owner, frame.width,
                frame.height, poses, frame.sprites.size, slot.markerCount)
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.HUD_GL_POSE_JNI,start,draws>=0,frame.sprites.size*8L,0)
            if(draws>=0){
                leasedFrames++
                PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_LEASED_POSITION_FRAMES)
                poseFrames++;poseBytes+=frame.sprites.size*8L
                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.HUD_RETAINED_POSE_APPLIED)
                if (draws > 0) drawTrace.render("hud.draw",0L,frames+1)
                return finishFrame(draws,frame.sprites.size)
            }
            // No swap has occurred. Revalidate textures and full packet in
            // this exact native owner; the old topology cannot authorize reuse.
            retainedTopology=null
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.HUD_RETAINED_POSE_REJECTED)
        }
        return -1
    }

    private fun packAndDraw(frame: OverlaySpriteFrame, retained: OverlayRasterFrame, topology: OverlaySpriteTopology?): Int {
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_DESCRIPTOR_PACKS)
        placementPacketBytes += frame.sprites.size.toLong() * SPRITE_BYTES
        packet.clear()
        textureIds.clear()
        for(sprite in frame.sprites) textureIds.putLong(sprite.asset.damageId)
        if(frame.sprites.isNotEmpty()){
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_PRESENCE_JNI_CALLS)
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_PRESENCE_INPUT_BYTES, frame.sprites.size.toLong() * Long.SIZE_BYTES)
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_PRESENCE_OUTPUT_BYTES, frame.sprites.size.toLong() * Int.SIZE_BYTES)
            val start=PlanA2ActivationEvidence.boundaryStart()
            val present=NativeHotPath.hudGlTexturePresence(owner,textureIds,frame.sprites.size,texturePresence)
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.HUD_GL_PRESENCE_JNI,start,present,frame.sprites.size*8L,frame.sprites.size*4L)
            check(present) {
                "Native GLES batched texture query failed"
            }
            texturePresenceBatches++
        }
        uploadedInFrame.clear()
        for ((index, sprite) in frame.sprites.withIndex()) {
            val asset = sprite.asset
            check(asset.width in 1..1024 && asset.height in 1..1024)
            val id = asset.damageId
            if (texturePresence.getInt(index * Int.SIZE_BYTES)==0 && uploadedInFrame.add(id)) {
                val bitmap = retained.bitmap(asset)
                PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_UPLOAD_JNI_CALLS)
                val start=PlanA2ActivationEvidence.boundaryStart()
                val directUpload=NativeHotPath.hudGlUploadBitmap(owner,id,bitmap)
                PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.HUD_GL_UPLOAD_JNI,start,directUpload,0,0)
                val uploaded = HudFramePath.upload(directUpload) {
                    val count = asset.width * asset.height
                    val pixels = fallbackPixels?.takeIf { it.size == count }
                        ?: IntArray(count).also { fallbackPixels = it }
                    val bytes = pixels.size.toLong() * Int.SIZE_BYTES
                    PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_UPLOAD_PIXEL_COPY_BYTES, bytes)
                    bitmap.getPixels(pixels, 0, asset.width, 0, 0, asset.width, asset.height)
                    PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_UPLOAD_JNI_CALLS)
                    val fallbackStart = PlanA2ActivationEvidence.boundaryStart()
                    NativeHotPath.hudGlUploadUnpremultipliedTexture(owner,id,asset.width,asset.height,pixels).also {
                        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.HUD_GL_UPLOAD_JNI,fallbackStart,it,bytes,0)
                    }
                }
                if(!uploaded){
                    android.util.Log.w(TAG,"HUD_GLES requested=RUST actual=ANDROID_GLES fallback=ASSET_UPLOAD_REJECTED before_clear=true assetBytes=${asset.bytes}")
                    error("Native GLES asset upload failed before frame clear")
                }
                uploadedAssets++
                uploadedBytes += asset.bytes
                asset.recordUpload(PlanA2ActivationEvidence.Metric.HUD_NATIVE_UPLOAD_BYTES)
                lastUploads++
            }
            val at = index * SPRITE_BYTES
            packet.putLong(at, id)
            packet.putInt(at + 8, asset.width)
            packet.putInt(at + 12, asset.height)
            packet.putFloat(at + 16, sprite.x)
            packet.putFloat(at + 20, sprite.y)
            packet.putFloat(at + 24, sprite.scaleX)
            packet.putFloat(at + 28, sprite.scaleY)
            packet.putFloat(at + 32, sprite.rotationDegrees)
            val clip = sprite.clip
            packet.putFloat(at + 36, clip?.left ?: 0f)
            packet.putFloat(at + 40, clip?.top ?: 0f)
            packet.putFloat(at + 44, clip?.right ?: frame.width.toFloat())
            packet.putFloat(at + 48, clip?.bottom ?: frame.height.toFloat())
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_DRAW_JNI_CALLS)
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_PLACEMENT_PACKET_BYTES, frame.sprites.size.toLong() * SPRITE_BYTES)
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_KOTLIN_PLACEMENT_RECORDS, frame.sprites.size.toLong())
        val start=PlanA2ActivationEvidence.boundaryStart()
        val draws = NativeHotPath.hudGlDraw(owner, frame.width, frame.height, packet, frame.sprites.size)
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.HUD_GL_FULL_JNI,start,draws>=0,frame.sprites.size*52L,0)
        if(draws<0){
            android.util.Log.w(TAG,"HUD_GLES requested=RUST actual=ANDROID_GLES fallback=DRAW_REJECTED_UNSWAPPED sprites=${frame.sprites.size}")
            error("Native GLES draw rejected; frame was not swapped")
        }
        fullFrames++
        retainedTopology=topology;retainedWidth=frame.width;retainedHeight=frame.height
        return finishFrame(draws,frame.sprites.size)
    }
    private fun finishFrame(draws:Int,spriteCount:Int):Int{
        frames++
        lastDrawCalls=draws
        if(frames==1L||frames%600L==0L)reportMetrics(spriteCount)
        return draws
    }

    fun trimHidden() {
        check(!closed)
        retainedTopology=null
        fallbackPixels = null
        check(NativeHotPath.hudGlTrim(owner)) { "Native GLES trim failed" }
    }

    override fun close() {
        check(retire()) { "Native GLES retirement unverified" }
    }

    /** Attempt GL deletion while the EGL context created by this owner is current. */
    fun retire(): Boolean {
        if (closed) return true
        val metrics=LongArray(5).takeIf{NativeHotPath.hudGlMetrics(owner,it)}
        if (!NativeHotPath.destroyHudGl(owner)) return false
        fallbackPixels = null
        closed = true
        android.util.Log.i(TAG, "HUD_GLES requested=RUST actual=RUST_GLES2_SPRITE_LAYER role=$role retirement=RELEASED frames=$frames " +
            "uploadedAssets=$uploadedAssets uploadedBytes=$uploadedBytes geometryUploadBytes=${metrics?.get(2) ?: -1L}")
        return true
    }

    /** EGL context destruction releases remaining GL names after a failed delete. */
    fun abandonAfterContextDestroyed(): Boolean {
        if (closed) return true
        if (!NativeHotPath.abandonHudGlAfterContextDestroyed(owner)) return false
        fallbackPixels = null
        closed = true
        android.util.Log.w(TAG, "HUD_GLES requested=RUST actual=RUST_GLES2_SPRITE_LAYER role=$role retirement=EGL_CONTEXT_DESTROYED frames=$frames")
        return true
    }

    private fun reportMetrics(spriteCount:Int) {
        val metrics=LongArray(5)
        if(!NativeHotPath.hudGlMetrics(owner,metrics))return
        peakResidentBytes=maxOf(peakResidentBytes,metrics[1])
        android.util.Log.i(TAG, "HUD_GLES requested=RUST actual=RUST_GLES2_SPRITE_LAYER role=$role frames=$frames sprites=$spriteCount " +
            "drawCalls=${metrics[4]} uploadedAssets=${metrics[3]} residentTextures=${metrics[0]} " +
            "residentTextureBytes=${metrics[1]} peakResidentTextureBytes=$peakResidentBytes " +
                "geometryUploadBytes=${metrics[2]} texturePresenceBatches=$texturePresenceBatches " +
                "placementPacketBytes=${placementPacketBytes+poseBytes} fullPlacementPacketBytes=$placementPacketBytes " +
                "fullPacketFrames=$fullFrames leasedPositionFrames=$leasedFrames retainedPoseFrames=$poseFrames retainedPoseBytes=$poseBytes kotlinRasterLeaseRetained=true proof=CURRENT_EGL_CONTEXT")
    }

    companion object {
        private const val TAG = "GrandVisorA3HUD"
        private const val MAX_PLACEMENTS = 1024
        private const val SPRITE_BYTES = 52
        internal fun premultiplyArgb(color:Int):Int {
            val alpha=color ushr 24
            fun channel(shift:Int)=(((color ushr shift) and 255)*alpha+127)/255
            return (alpha shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
        }
    }
}

/** Only a rejected unswapped operation can enter the expensive branch.
 * A zero-draw success (empty roster) still owns the frame. */
internal object HudFramePath {
    inline fun draw(retainedDraws: Int, pack: () -> Int): Int =
        if (retainedDraws >= 0) retainedDraws else pack()

    inline fun upload(direct: Boolean, convert: () -> Boolean): Boolean {
        if (direct) {
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_DIRECT_TEXTURE_ACCEPTED)
            return true
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.HUD_TEXTURE_CONVERSIONS)
        return convert()
    }
}
