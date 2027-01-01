package app.grandvisor.cast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.grandvisor.cast.local.FcastConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class DirectCastRoute(val tileId: Int, val contentId: Long, val channel: Int, val label: String)

internal sealed interface LocalCastMedia {
    data class Archive(val relay: SceneCastRelay) : LocalCastMedia
    data class Native(val session: NativeComposedCastSession) : LocalCastMedia
    data class Direct(val route: DirectCastRoute) : LocalCastMedia
}

/** Main-thread owner of Cast media routes, connection and asynchronous producers.
 * A replacement keeps the previous media route until actual receiver rendering.
 * The AppState facade still owns the UI and playback decisions, not resource lifetimes. */
internal class CastResourceCoordinator(private val scope: CoroutineScope,
                                       private val retirementWaitMs: Long,
                                       private val onMediaRetired: () -> Unit) {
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
    private var retiredNativePump: Job? = null

    private val retiredArchive = mutableListOf<SceneCastRelay>()
    private val retiredNative = mutableListOf<NativeComposedCastSession>()
    private val retiredBaked = mutableListOf<BakedCastLiveSession>()
    private val closingBaked = CastRetirementInventory<BakedCastLiveSession>(2) { owner ->
        owner.mediaRetirementVerified() && owner.graphicsRetirementVerified()
    }
    private val closingArchive = CastRetirementInventory<SceneCastRelay>(2) { it.retirementVerified() }
    private val closingNative = CastRetirementInventory<NativeComposedCastSession>(2) { it.retirementVerified() }
    private var retirementAdmissionFailed = false
    private fun <T : Any> trackRetirement(inventory: CastRetirementInventory<T>, owner: T,
                                         awaitRetirement: suspend (T) -> Boolean) {
        try {
            if (inventory.track(owner)) scope.launch {
                // The signal only wakes admission. The current receiver,
                // decoder and all remaining inventory checks still apply.
                if (withTimeoutOrNull(retirementWaitMs) { awaitRetirement(owner) } == true) onMediaRetired()
            }
        }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_RETIREMENT_INVENTORY_FAILED type=${failure.javaClass.simpleName}")
        }
    }
    val active get() = archive != null || baked != null || native != null || direct != null
    val hasRetiredMedia get() = retirementAdmissionFailed || retiredArchive.isNotEmpty() || retiredNative.isNotEmpty() ||
        retiredNativePump != null || retiredBaked.isNotEmpty() || closingBaked.hasPending() || closingArchive.hasPending() || closingNative.hasPending()

    /** A second replacement before confirmation would accumulate unbounded media. */
    fun ensureReplacementCapacity() {
        check(!hasRetiredMedia) { "Previous TV media transition has not been confirmed" }
    }

    fun retireArchive(except: SceneCastRelay? = null) {
        archive?.takeIf { it !== except }?.let { retiredArchive += it }
        archive = null
    }

    fun retireBaked() {
        stopBakedProducer()
        baked?.let { retiredBaked += it }; baked = null
    }

    fun retireNative(keepPublishing: NativeComposedCastSession? = null) {
        if (keepPublishing != null && native === keepPublishing) {
            check(retiredNative.isEmpty() && retiredNativePump == null)
            retiredNativePump = nativePump
        } else nativePump?.cancel()
        nativePump = null
        native?.let { retiredNative += it }
        native = null
    }

    fun localMedia(): LocalCastMedia? = if (baked != null) null else
        archive?.let { LocalCastMedia.Archive(it) } ?: native?.let { LocalCastMedia.Native(it) } ?:
        direct?.let { LocalCastMedia.Direct(it) }

    /** The paired receiver still owns the previous media load. Its direct path has
     * no sender relay or producer to retain. The captured route restores its controls. */
    fun restoreLocalMedia(incumbent: LocalCastMedia, rejected: LocalCastMedia): Boolean {
        if (localMedia() != rejected || retiredBaked.isNotEmpty()) return false
        val ownsIncumbent = when (incumbent) {
            is LocalCastMedia.Archive -> retiredArchive.singleOrNull() === incumbent.relay && retiredNative.isEmpty()
            is LocalCastMedia.Native -> retiredNative.singleOrNull() === incumbent.session && retiredArchive.isEmpty()
            is LocalCastMedia.Direct -> retiredArchive.isEmpty() && retiredNative.isEmpty()
        }
        if (!ownsIncumbent) return false
        retiredArchive.clear()
        retiredNative.clear()
        when (rejected) {
            is LocalCastMedia.Archive -> {
                archive = null
                closeArchiveSession(rejected.relay)
            }
            is LocalCastMedia.Native -> {
                nativePump?.cancel()
                nativePump = null
                native = null
                closeNativeSession(rejected.session)
            }
            is LocalCastMedia.Direct -> direct = null
        }
        when (incumbent) {
            is LocalCastMedia.Archive -> archive = incumbent.relay
            is LocalCastMedia.Native -> {
                native = incumbent.session
                nativePump = retiredNativePump
                retiredNativePump = null
            }
            is LocalCastMedia.Direct -> direct = incumbent.route
        }
        return true
    }

    fun closeBakedSession(owner: BakedCastLiveSession?) {
        if (owner == null) return
        try { owner.close() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_CLOSE_FAILED route=Baked type=${failure.javaClass.simpleName}")
        } finally { trackRetirement(closingBaked, owner, BakedCastLiveSession::awaitMediaRetirement) }
    }

    fun closeArchiveSession(owner: SceneCastRelay?) {
        if (owner == null) return
        try { owner.close() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_CLOSE_FAILED route=Archive type=${failure.javaClass.simpleName}")
        } finally { trackRetirement(closingArchive, owner, SceneCastRelay::awaitRetirement) }
    }

    fun closeNativeSession(owner: NativeComposedCastSession?) {
        if (owner == null) return
        try { owner.close() }
        catch (failure: Exception) {
            retirementAdmissionFailed = true
            android.util.Log.e("PitwallCast", "CAST_OWNER_CLOSE_FAILED route=Native type=${failure.javaClass.simpleName}")
        } finally { trackRetirement(closingNative, owner, NativeComposedCastSession::awaitRetirement) }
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
        retiredNativePump?.cancel()
        retiredNativePump = null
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

    fun releaseMedia(keepBaked: BakedCastLiveSession? = null) {
        preparationJob?.cancel(); preparationJob = null
        sceneJob?.cancel(); sceneJob = null
        nativePump?.cancel(); nativePump = null
        val keepProducer = keepBaked != null && baked === keepBaked
        val oldBaked = if (keepProducer) null else baked
        if (!keepProducer) {
            stopBakedProducer()
            baked = null
        }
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
