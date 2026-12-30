package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.A4SwitchTiming

/**
 * One authorization generation. Only overlapping callers share a read. A
 * successful join owns its own short-lived copy and still parses and validates
 * it against its own HLS parent. No completed HTTP body stays in this table.
 */
internal class ArchiveMetadataFlights {
    companion object {
        // A picker and the metadata registry may point at the same
        // producer. Never pay both full timeout budgets for that read.
        fun remainingJoinMs(pickerStart:Long?,now:Long):Long = when {
            pickerStart==null -> 2500L
            pickerStart<0 || now<pickerStart -> 0L
            else -> (1800L-(now-pickerStart)).coerceAtLeast(0L)
        }
    }
    private data class Key(val uri: Uri, val network: Any, val role: A4SwitchTiming.Role,
                           val range: Pair<Long, Long>?)
    private val pending = mutableMapOf<Key, MutableList<PickerMasterRead>>()
    // Keep followers addressable through delivery even after the producer
    // stops taking subscriptions. Each one owns its own cancellation.
    private val followers = mutableSetOf<PickerMasterRead>()
    private var retired = false

    @Synchronized fun idleForTrial() = !retired && pending.isEmpty() && followers.isEmpty()

    fun retire() {
        val cancelled = synchronized(this) {
            retired = true
            pending.clear()
            followers.toList().also { followers.clear() }
        }
        cancelled.forEach { it.retire() }
    }

    fun read(uri: Uri, scope: Any, role: A4SwitchTiming.Role, range: Pair<Long, Long>?,
             currentScope: () -> Any?, timing: A4SwitchTiming?, maxBytes: Int,
             trackJoinedCopies: Boolean = false,
             load: () -> CmafHttpReader.Response): CmafHttpReader.Response =
        readWithin(uri,scope,role,range,currentScope,timing,maxBytes,trackJoinedCopies,null,load)

    fun readWithin(uri:Uri,scope:Any,role:A4SwitchTiming.Role,range:Pair<Long,Long>?,
                   currentScope:()->Any?,timing:A4SwitchTiming?,maxBytes:Int,
                   trackJoinedCopies:Boolean,pickerStart:Long?,
                   load:()->CmafHttpReader.Response):CmafHttpReader.Response {
        fun openCurrent(): CmafHttpReader.Response {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Archive metadata read cancelled")
            if (currentScope() != scope) throw java.io.IOException("Archive network changed")
            if (synchronized(this) { retired }) throw java.io.IOException("Archive authorization ended")
            return load()
        }
        val entered = android.os.SystemClock.elapsedRealtime()
        val allowance = remainingJoinMs(pickerStart, entered)
        if (currentScope() != scope) throw java.io.IOException("Archive network changed")
        val key = Key(uri, scope, role, range)
        var leader = false
        val waiter = synchronized(this) {
            val peers = pending[key]
            when {
                retired -> throw java.io.IOException("Archive authorization ended")
                peers != null && peers.size < 4 && followers.size < 16 * 4 -> PickerMasterRead(trackJoinedCopies).also {
                    check(it.begin(uri, scope, range) && it.promoteActive())
                    peers.add(it)
                    followers.add(it)
                }
                peers == null && pending.size < 16 -> {
                    leader = true
                    pending[key] = mutableListOf()
                    null
                }
                peers != null && pickerStart != null ->
                    throw ArchiveVodMediaException("Archive metadata subscriptions full", true)
                else -> null // unrelated reads keep the existing bounded registry
            }
        }
        if (waiter != null) {
            val start = android.os.SystemClock.elapsedRealtime()
            val remaining = (allowance - (start - entered).coerceAtLeast(0L)).coerceAtLeast(0L)
            val response = try { waiter.join(uri, scope, remaining, range, deferBusy = pickerStart != null) }
                finally {
                    synchronized(this) {
                        pending[key]?.remove(waiter)
                        followers.remove(waiter)
                    }
                }
            val now = android.os.SystemClock.elapsedRealtime()
            if (response != null) {
                var adopted = false
                try {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Archive metadata join cancelled")
                    if (response.bytes.size <= maxBytes && currentScope() == scope &&
                        maxOf(response.metadataExpiresAtMs, response.snapshotUntilMs) > now &&
                        synchronized(this) { !retired }) {
                        timing?.metadataJoined(role, now - start)
                        adopted = true
                        return response
                    }
                } finally {
                    if (!adopted) {
                        response.bytes.fill(0)
                        response.closeCharge()
                    }
                }
            }
            // Failed, oversized, uncacheable or cancelled leader. This caller
            // still has its normal standalone authorized request.
            return openCurrent()
        }

        if (!leader) return openCurrent()
        var response: CmafHttpReader.Response? = null
        try {
            return openCurrent().also { response = it }
        } finally {
            // Never hold the entire flight registry during up to four
            // 512 KiB copies and memory accounting. Once detached, a new
            // leader for this key cannot inherit these subscribers.
            val peers = synchronized(this) { pending.remove(key) }
            if (!peers.isNullOrEmpty()) {
                var delivered = 0
                try {
                    val network = currentScope()
                    for (peer in peers) {
                        peer.finish(response, network)
                        delivered++
                    }
                } finally {
                    for (i in delivered until peers.size) peers[i].retire()
                }
            }
        }
    }
}
