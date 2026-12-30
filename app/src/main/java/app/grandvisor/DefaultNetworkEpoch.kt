package app.grandvisor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** One process-wide default-network observation. Unknown is never eligible for
 * metadata reuse. The opaque epoch changes on every known/unknown transition,
 * including loss and later reuse of the same OS handle. */
internal class DefaultNetworkEpochReducer {
    data class Snapshot(val generation: Long, val known: Boolean, val handle: Long?)
    data class Observation(val sequence: Long, val snapshot: Snapshot)
    private var state = Snapshot(0, false, null)
    private var observationSequence = 0L
    @Synchronized fun snapshot(): Snapshot = state
    /** Sequence and generation are captured together so an earlier caller
     * cannot assign a later network generation to an older sequence. */
    @Synchronized fun observe(): Observation =
        Observation(Math.incrementExact(observationSequence).also { observationSequence = it }, state)
    @Synchronized fun unknown(): Snapshot = update(false, null)
    // Android's absent-default sentinel must never be a known reusable epoch.
    @Synchronized fun observed(handle: Long?): Snapshot =
        if (handle == null || handle == 0L) update(false, null) else update(true, handle)
    @Synchronized fun lost(handle: Long, actual: Long?): Snapshot {
        if (!state.known || state.handle != handle) return state
        // If the OS still reports the just-lost handle, neither its loss nor
        // continued validity is independently confirmed. Fail closed.
        return if (actual == null || actual == 0L || actual == handle) update(false, null) else update(true, actual)
    }
    private fun update(known: Boolean, handle: Long?): Snapshot {
        if (state.known != known || state.handle != handle)
            state = Snapshot(Math.incrementExact(state.generation), known, handle)
        return state
    }
}

internal object DefaultNetworkEpoch {
    private val reducer = DefaultNetworkEpochReducer()
    private val lock = Any()
    private var manager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun configure(context: Context?) {
        if (context == null) return
        synchronized(lock) {
            if (callback != null) return
            val service = runCatching { context.applicationContext.getSystemService(ConnectivityManager::class.java) }.getOrNull()
                ?: return
            val observer = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) { if (callback !== this) return; reducer.observed(read(service)) }
                    MediaOriginRecovery.networkChanged(reducer.observe())
                }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    synchronized(lock) { if (callback !== this) return; reducer.observed(read(service)) }
                    MediaOriginRecovery.networkChanged(reducer.observe())
                }
                override fun onLost(network: Network) {
                    synchronized(lock) { if (callback !== this) return; reducer.lost(network.networkHandle, read(service)) }
                    MediaOriginRecovery.networkChanged(reducer.observe())
                }
            }
            try {
                service.registerDefaultNetworkCallback(observer)
                manager = service
                callback = observer
                reducer.observed(read(service))
            } catch (_: Exception) {
                reducer.unknown()
            }
        }
        MediaOriginRecovery.networkChanged(reducer.observe())
    }
    private fun read(service: ConnectivityManager): Long? = runCatching {
        service.activeNetwork?.networkHandle?.takeUnless { it == 0L }
    }.getOrNull()
    fun snapshot(): DefaultNetworkEpochReducer.Snapshot = reducer.snapshot()
    fun observe(): DefaultNetworkEpochReducer.Observation = reducer.observe()
}
