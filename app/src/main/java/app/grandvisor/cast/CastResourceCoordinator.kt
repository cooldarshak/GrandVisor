package app.grandvisor.cast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.grandvisor.cast.local.FcastConnection
import kotlinx.coroutines.Job

internal data class DirectCastRoute(val tileId: Int, val contentId: Long, val channel: Int, val label: String)

/** Main-thread owner of Cast media routes, connection and asynchronous producers.
 * A replacement keeps the previous media route until actual receiver rendering.
 * The AppState facade still owns the UI and playback decisions, not resource lifetimes. */
internal class CastResourceCoordinator {
    var archive by mutableStateOf<SceneCastRelay?>(null)
    var baked by mutableStateOf<BakedCastLiveSession?>(null)
    private var bakedProducer: AutoCloseable? = null
    fun installBakedProducer(session: BakedCastLiveSession, producer: AutoCloseable) {
        check(baked === session && bakedProducer == null)
        bakedProducer = producer
    }
    fun stopBakedProducer() {
        val previous = bakedProducer
        bakedProducer = null
        if (previous != null) baked?.beginCaptureRetirement()
        closeOwner(previous)
    }
    var native by mutableStateOf<NativeComposedCastSession?>(null)
    var direct by mutableStateOf<DirectCastRoute?>(null)
    var preparingNative: NativeComposedCastSession? = null
    var connection: FcastConnection? = null
    var connectionJob: Job? = null
    var preparationJob: Job? = null
    var sceneJob: Job? = null
    var nativePump: Job? = null

    private val retiredArchive = mutableListOf<SceneCastRelay>()
    private val retiredNative = mutableListOf<NativeComposedCastSession>()
    private val retiredBaked = mutableListOf<BakedCastLiveSession>()
    private val closingBaked = CastRetirementInventory<BakedCastLiveSession>(2) { owner ->
        owner.mediaRetirementVerified() && owner.graphicsRetirementVerified()
    }
    private val closingArchive = CastRetirementInventory<SceneCastRelay>(2) { it.retirementVerified() }
    private val closingNative = CastRetirementInventory<NativeComposedCastSession>(2) { it.retirementVerified() }
    private var retirementAdmissionFailed = false
    private fun trackRetirement(action: () -> Unit) {
        try { action() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_RETIREMENT_INVENTORY_FAILED type=${failure.javaClass.simpleName}")
        }
    }
    val active get() = archive != null || baked != null || native != null || direct != null
    val hasRetiredMedia get() = retirementAdmissionFailed || retiredArchive.isNotEmpty() || retiredNative.isNotEmpty() ||
        retiredBaked.isNotEmpty() || closingBaked.hasPending() || closingArchive.hasPending() || closingNative.hasPending()

    /** A second replacement before confirmation would accumulate unbounded media. */
    fun ensureReplacementCapacity() {
        check(!hasRetiredMedia) { "Previous TV media transition has not been confirmed" }
    }

    fun retireArchive(except: SceneCastRelay? = null) {
        archive?.takeIf { it !== except }?.let { retiredArchive += it }
        archive = null
    }

    /** The receiver kept the previous clear relay and never installed the candidate. */
    fun restoreArchive(incumbent: SceneCastRelay, rejected: SceneCastRelay): Boolean {
        if (archive !== rejected || retiredArchive.singleOrNull() !== incumbent) return false
        retiredArchive.clear()
        archive = incumbent
        closeArchiveSession(rejected)
        return true
    }

    fun retireBaked() {
        stopBakedProducer()
        baked?.let { retiredBaked += it }; baked = null
    }

    fun retireNative() {
        nativePump?.cancel(); nativePump = null
        native?.let { retiredNative += it }
        native = null
    }

    /** The receiver refused the candidate before requesting replacement authorization. */
    fun restoreNative(incumbent: NativeComposedCastSession, rejected: NativeComposedCastSession): Boolean {
        if (native !== rejected || retiredNative.singleOrNull() !== incumbent) return false
        nativePump?.cancel()
        nativePump = null
        retiredNative.clear()
        native = incumbent
        closeNativeSession(rejected)
        return true
    }

    fun closeBakedSession(owner: BakedCastLiveSession?) {
        if (owner == null) return
        try { owner.close() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_CLOSE_FAILED route=Baked type=${failure.javaClass.simpleName}")
        } finally { trackRetirement { closingBaked.track(owner) } }
    }

    fun closeArchiveSession(owner: SceneCastRelay?) {
        if (owner == null) return
        try { owner.close() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_CLOSE_FAILED route=Archive type=${failure.javaClass.simpleName}")
        } finally { trackRetirement { closingArchive.track(owner) } }
    }

    fun closeNativeSession(owner: NativeComposedCastSession?) {
        if (owner == null) return
        try { owner.close() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_CLOSE_FAILED route=Native type=${failure.javaClass.simpleName}")
        } finally { trackRetirement { closingNative.track(owner) } }
    }

    private fun closeOwner(owner: AutoCloseable?) {
        try {
            when (owner) {
                is BakedCastLiveSession -> closeBakedSession(owner)
                is SceneCastRelay -> closeArchiveSession(owner)
                is NativeComposedCastSession -> closeNativeSession(owner)
                else -> owner?.close()
            }
        } catch (failure: Exception) {
            // A producer or transport close may have failed before its
            // resource owner could publish a retirement acknowledgement.
            // Continue closing independent owners, but refuse replacement.
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_RELEASE_FAILED type=${failure.javaClass.simpleName}")
        }
    }

    fun confirmRendering() {
        val oldArchive = retiredArchive.toList(); retiredArchive.clear()
        val oldNative = retiredNative.toList(); retiredNative.clear()
        val oldBaked = retiredBaked.toList(); retiredBaked.clear()
        oldBaked.forEach(::closeOwner)
        oldArchive.forEach(::closeOwner)
        oldNative.forEach(::closeOwner)
    }

    fun retainedCompositionGroups(): Set<String> = buildSet {
        native?.let { add(it.compositionGroup) }
        preparingNative?.let { add(it.compositionGroup) }
        retiredNative.forEach { add(it.compositionGroup) }
        closingNative.pendingOwners().forEach { add(it.compositionGroup) }
    }

    fun releaseMedia() {
        preparationJob?.cancel(); preparationJob = null
        sceneJob?.cancel(); sceneJob = null
        nativePump?.cancel(); nativePump = null
        stopBakedProducer()
        val oldBaked = baked; baked = null
        val oldNative = native; native = null
        val oldPreparing = preparingNative; preparingNative = null
        val oldArchive = archive; archive = null
        direct = null
        closeOwner(oldBaked)
        closeOwner(oldNative)
        if (oldPreparing !== oldNative) closeOwner(oldPreparing)
        closeOwner(oldArchive)
        confirmRendering()
    }

    fun closeConnection() {
        val previous = connection; connection = null
        connectionJob?.cancel(); connectionJob = null
        closeOwner(previous)
    }
}
