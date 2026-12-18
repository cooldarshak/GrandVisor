package app.grandvisor

import app.grandvisor.tiled.NativeHotPath
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A3 retained pose state candidate. Rust keeps the immutable projection and
 * temporal smoothing history in a generation-scoped owner. Compact local-map
 * frames sample and project in one Rust call; the renderer and its scene remain
 * Android-owned, with the legacy packet path retained as a guarded fallback.
 */
internal class NativeMapPoseCandidate(projection: FloatArray, roster: Collection<String>) : AutoCloseable {
    private val slots = roster.distinct().sorted().mapIndexed { index, number -> number to index }.toMap()
    private var input:ByteBuffer?=null
    private var output:ByteBuffer?=null
    private val owner = if (projection.size == 7 && slots.size <= MAX_DRIVERS)
        NativeHotPath.createRetainedMapPose(projection.copyOf()) else 0L
    private var closed = false
    private var nativeFailed = false
    private var failureReported = false
    private var qualityControl = false
    private var successfulFrames = 0L
    private var submittedCommands = 0L
    private var kotlinPacketCalls = 0L
    private var fusedFrames = 0L

    internal val nativeOwner:Long @Synchronized get()=if(closed||nativeFailed)0L else owner
    internal val kotlinPacketCallsForDiagnostics:Long @Synchronized get()=kotlinPacketCalls
    internal fun slotFor(number:String):Int=slots[number]?:-1

    init {
        if (owner == 0L) reportFallback(if (projection.size != 7 || slots.size > MAX_DRIVERS) "INITIAL_GEOMETRY_OR_ROSTER" else "NATIVE_OWNER_UNAVAILABLE")
        else android.util.Log.i(TAG, "MAP_POSE owner=RUST_RETAINED_STATE renderer=EXISTING_ANDROID proof=OWNER_CREATED")
    }

    /** Current coordinates cross JNI; persistent projection/history do not. */
    @Synchronized fun draw(cars: List<OverlayMotionCar>, time: Long, epoch: Long, lag: Float,
                           present: (OverlayMotionCar, Float, Float) -> Unit): Boolean {
        if (closed || owner == 0L || nativeFailed) return false
        // The diagnostic caller invokes qualityTraceControl() instead of
        // draw() for the sampled frame. Clear that one-frame marker here.
        qualityControl = false
        if (cars.size > MAX_DRIVERS) return unavailable("CAPACITY")
        val inputBuffer=input?:ByteBuffer.allocateDirect(INPUT_BYTES).order(ByteOrder.LITTLE_ENDIAN).also{input=it}
        val outputBuffer=output?:ByteBuffer.allocateDirect(OUTPUT_BYTES).order(ByteOrder.LITTLE_ENDIAN).also{output=it}
        inputBuffer.clear()
        for (i in cars.indices) {
            val car = cars[i]
            val slot = slots[car.number] ?: return unavailable("ROSTER")
            val at = i * INPUT_STRIDE
            inputBuffer.putInt(at, slot)
            inputBuffer.putFloat(at + 4, car.x)
            inputBuffer.putFloat(at + 8, car.y)
        }
        kotlinPacketCalls++
        val callStart=PlanA2ActivationEvidence.boundaryStart()
        val accepted=NativeHotPath.retainedMapPoseFrame(owner,time,epoch,lag,cars.size,inputBuffer,outputBuffer)
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.MAP_LEGACY_JNI,
            callStart,accepted,cars.size*INPUT_STRIDE.toLong(),cars.size*OUTPUT_STRIDE.toLong())
        if(!accepted)return unavailable("NATIVE_REJECTED")
        for (i in cars.indices) {
            val at = i * OUTPUT_STRIDE
            present(cars[i], outputBuffer.getFloat(at), outputBuffer.getFloat(at + 4))
        }
        successfulFrames++
        submittedCommands += cars.size
        if (cars.isNotEmpty()) {
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_NATIVE_DRAW)
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_LEGACY_PACKET_DRAW)
        }
        if (successfulFrames == 1L || successfulFrames % 600L == 0L) {
            android.util.Log.i(TAG, "MAP_POSE owner=RUST_RETAINED_STATE active_frames=$successfulFrames commands=$submittedCommands renderer=EXISTING_ANDROID")
        }
        return true
    }

    /** Consume output from nativeSampleBoundMapPose. This route has already
     * sampled compact timing and projected inside Rust, so it deliberately
     * skips the legacy Kotlin ByteBuffer packing and second pose JNI call. */
    @Synchronized fun drawFused(cars:List<OverlayDrawCar>,projectedBySource:FloatArray,
            present:(OverlayMotionCar,Float,Float)->Unit):Boolean {
        if(closed||owner==0L||nativeFailed||cars.size>MAX_DRIVERS)return false
        qualityControl=false
        // Validate the entire roster before the first placement. A duplicate
        // point cannot be undone once handed to the sprite lanes.
        var emittedSlots=0
        var emittedSources=0
        for(car in cars){
            val slot=slots[car.number]?:return unavailable("ROSTER")
            val source=car.sourceIndex
            val at=source*2
            if(source !in 0 until projectedBySource.size/2||!projectedBySource[at].isFinite()||
                !projectedBySource[at+1].isFinite())return unavailable("FUSED_OUTPUT")
            // Slot is checked even though output is source-indexed; this keeps
            // roster replacement and timing-order changes fail-closed.
            if(slot !in 0 until MAX_DRIVERS || source !in 0 until MAX_DRIVERS)return unavailable("ROSTER_SLOT")
            val driverBit=1 shl slot
            val sourceBit=1 shl source
            if((emittedSlots and driverBit)!=0 || (emittedSources and sourceBit)!=0)
                return unavailable("DUPLICATE_FUSED_MARKER")
            emittedSlots=emittedSlots or driverBit
            emittedSources=emittedSources or sourceBit
        }
        for(car in cars){val at=car.sourceIndex*2;present(car,projectedBySource[at],projectedBySource[at+1])}
        successfulFrames++
        submittedCommands+=cars.size
        if(cars.isNotEmpty()){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_NATIVE_DRAW)
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_FUSED_DRAW)
        }
        fusedFrames++
        if(fusedFrames==1L||fusedFrames%600L==0L)
            android.util.Log.i(TAG,"MAP_POSE owner=RUST_RETAINED_STATE active_frames=$successfulFrames commands=$submittedCommands renderer=EXISTING_ANDROID fused_frames=$fusedFrames kotlin_pose_packet_calls=$kotlinPacketCalls last_frame_kotlin_pose_packets=0 last_frame_kotlin_interpolation=0 last_frame_kotlin_projection=0")
        return true
    }

    @Synchronized fun qualityTraceControl() {
        if (closed || qualityControl) return
        qualityControl = true
        if (owner > 0L && !NativeHotPath.resetRetainedMapPose(owner)) {
            unavailable("TRACE_HANDOFF_RESET_FAILED")
            return
        }
        PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_FALLBACK)
        android.util.Log.i(TAG, "MAP_POSE owner=KOTLIN reason=DETAILED_QUALITY")
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        input=null
        output=null
        if (owner > 0L && !NativeHotPath.destroyRetainedMapPose(owner)) {
            android.util.Log.w(TAG, "MAP_POSE owner=RUST_RETAINED_STATE retirement=UNVERIFIED")
        } else if (owner > 0L) {
            android.util.Log.i(TAG, "MAP_POSE owner=RUST_RETAINED_STATE retirement=RELEASED active_frames=$successfulFrames")
        }
    }

    private fun unavailable(reason: String): Boolean {
        nativeFailed = true
        if (!failureReported) {
            failureReported = true
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_FALLBACK)
            android.util.Log.w(TAG, "MAP_POSE owner=KOTLIN fallback_reason=$reason rust_frames=$successfulFrames")
        }
        return false
    }

    private fun reportFallback(reason: String) {
        if (!failureReported) {
            failureReported = true
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.MAP_FALLBACK)
            android.util.Log.i(TAG, "MAP_POSE owner=KOTLIN fallback_reason=$reason")
        }
    }

    companion object {
        private const val TAG = "GrandVisorA3HUD"
        private const val MAX_DRIVERS = 32
        private const val INPUT_STRIDE = 12
        private const val OUTPUT_STRIDE = 8
        private const val INPUT_BYTES = MAX_DRIVERS * INPUT_STRIDE
        private const val OUTPUT_BYTES = MAX_DRIVERS * OUTPUT_STRIDE
    }
}
