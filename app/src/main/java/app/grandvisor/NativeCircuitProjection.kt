package app.grandvisor

import app.grandvisor.tiled.NativeHotPath

/** One immutable native vertex/index owner per exact TrackGeometry, shared
 * by map/edge-map/Cast. Weak keys and weak handles avoid retaining a timing
 * session or its native owner after the last projection retires. */
internal object NativeCircuitOwners {
    private val owners=java.util.WeakHashMap<TrackGeometry,java.lang.ref.WeakReference<NativeHotPath.CircuitGeometry>>()
    @Synchronized fun acquire(geometry:TrackGeometry):NativeHotPath.CircuitGeometry? {
        geometry.retainedNativeCircuit()?.let{return it}
        owners[geometry]?.get()?.let{return it}
        return try{NativeHotPath.createCircuitGeometry(geometry.outline)?.also{owners[geometry]=java.lang.ref.WeakReference(it)}}
        catch(_:OutOfMemoryError){null}
    }
}

/** Each projection owns only mutable result scratch; the immutable circuit
 * vertex/index allocation is retained in the shared Rust registry. */
internal class NativeCircuitProjection(geometry: TrackGeometry) {
    private val owner=NativeCircuitOwners.acquire(geometry)
    private val outlineCount = geometry.outline.size
    private val xy = FloatArray(128)
    val fractions = FloatArray(64)
    val order = IntArray(64)
    private val point = FloatArray(4)
    private var failed = owner == null
    private var reported: Boolean? = null

    private fun result(success: Boolean): Boolean {
        if (!success) failed = true
        if (reported != success) {
            reported = success
            android.util.Log.i("PitwallNativeHotPath", "MAP_GEOMETRY_ENGINE requested=RUST actual=" +
                if (success) "RUST reason=GEOMETRY_PROJECTED" else "JVM reason=NATIVE_GEOMETRY_UNAVAILABLE")
        }
        return success
    }
    /** Structural-revision output, consumed once to construct the retained platform path. */
    fun projectOutline(projection: FloatArray): FloatArray? {
        if (failed) return null
        val out = FloatArray(outlineCount)
        val callStart=PlanA2ActivationEvidence.boundaryStart()
        val accepted=requireNotNull(owner).outline(projection,out)
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.CIRCUIT_OUTLINE_JNI,
            callStart,accepted,projection.size*4L,out.size*4L)
        if(!result(accepted))return null
        android.util.Log.i("GrandVisorA3HUD", "MAP_CIRCUIT owner=RUST vertices=${out.size/2} kotlin_vertex_projection=0 scope=STRUCTURAL_REVISION")
        return out
    }
    fun project(cars: List<OverlayMotionCar>): Boolean {
        if (failed || cars.size > 64) return result(false)
        for (i in cars.indices) {
            xy[2*i] = cars[i].x
            xy[2*i+1] = cars[i].y
        }
        return result(requireNotNull(owner).project(xy,cars.size,fractions,order))
    }
    fun progress(x: Float, y: Float): Float? {
        if (failed) { result(false); return null }
        xy[0] = x; xy[1] = y
        return if (result(requireNotNull(owner).project(xy,1,fractions,order)))
            fractions[0] else null
    }
    /** Scratch valid only until the next call, consumed synchronously by draw. */
    fun pointAt(fraction: Float): FloatArray? {
        if (failed) { result(false); return null }
        return if (result(requireNotNull(owner).point(fraction,point))) point else null
    }
}
