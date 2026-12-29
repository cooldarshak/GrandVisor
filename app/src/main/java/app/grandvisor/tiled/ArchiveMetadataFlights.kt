package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.A4SwitchTiming

/**
 * One authorization generation. Only overlapping callers share a read. A
 * successful join owns its own short-lived copy and still parses and validates
 * it against its own HLS parent. No completed HTTP body stays in this table.
 */
internal class ArchiveMetadataFlights {
    private data class Key(val uri: Uri, val network: Any, val role: A4SwitchTiming.Role,
                           val range: Pair<Long, Long>?)
    private val pending = mutableMapOf<Key, MutableList<PickerMasterRead>>()
    private var retired = false

    @Synchronized fun idleForTrial() = !retired && pending.isEmpty()

    @Synchronized fun retire() {
        retired = true
        pending.values.forEach { waiters -> waiters.forEach { it.retire() } }
        pending.clear()
    }

    fun read(uri: Uri, scope: Any, role: A4SwitchTiming.Role, range: Pair<Long, Long>?,
             currentScope: () -> Any?, timing: A4SwitchTiming?, maxBytes: Int,
             trackJoinedCopies: Boolean = false,
             load: () -> CmafHttpReader.Response): CmafHttpReader.Response {
        fun openCurrent(): CmafHttpReader.Response {
            if (currentScope() != scope) throw java.io.IOException("Archive network changed")
            return load()
        }
        if (currentScope() != scope) throw java.io.IOException("Archive network changed")
        val key = Key(uri, scope, role, range)
        var leader = false
        val waiter = synchronized(this) {
            val peers = pending[key]
            when {
                retired -> throw java.io.IOException("Archive authorization ended")
                peers != null && peers.size < 4 -> PickerMasterRead(trackJoinedCopies).also {
                    check(it.begin(uri, scope, range) && it.promoteActive())
                    peers.add(it)
                }
                peers == null && pending.size < 16 -> {
                    leader = true
                    pending[key] = mutableListOf()
                    null
                }
                else -> null // overflow bypasses coalescing
            }
        }
        if (waiter != null) {
            val start = android.os.SystemClock.elapsedRealtime()
            val response = try { waiter.join(uri, scope, 2_500L, range) }
                finally { synchronized(this) { pending[key]?.remove(waiter) } }
            val now = android.os.SystemClock.elapsedRealtime()
            val active = synchronized(this) { !retired }
            if (response != null && response.bytes.size <= maxBytes && active && currentScope() == scope &&
                maxOf(response.metadataExpiresAtMs, response.snapshotUntilMs) > now) {
                timing?.metadataJoined(role, now - start)
                return response
            }
            response?.bytes?.fill(0)
            response?.closeCharge()
            if (!active) throw java.io.IOException("Archive authorization ended")
            // Failed, oversized, uncacheable or cancelled leader. This caller
            // still has its normal standalone authorized request.
            return openCurrent()
        }

        if (!leader) return openCurrent()
        var response: CmafHttpReader.Response? = null
        try {
            return openCurrent().also { response = it }
        } finally {
            val network = currentScope()
            synchronized(this) {
                pending.remove(key)?.forEach { it.finish(response, network) }
            }
        }
    }
}
