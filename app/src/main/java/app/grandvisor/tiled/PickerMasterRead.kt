package app.grandvisor.tiled

import android.net.Uri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One picker receipt, one active manifest request, one foreground consumer.
 * Registration must precede completion. No completed response is offered for
 * a later lookup, even within the same playback session. */
internal class PickerMasterRead(private val trackDelivery: Boolean = false) {
    private var url: String? = null
    private var network: Any? = null
    private var range: Pair<Long,Long>? = null
    @Synchronized fun promoteActive(): Boolean = url?.let { promote(it) } ?: false
    private val done = CountDownLatch(1)
    private var retired = false
    @Synchronized fun retire() {
        retired = true
        delivery?.bytes?.fill(0)
        delivery?.closeCharge()
        delivery = null
        network = null
        url = null
        range = null
        done.countDown()
    }
    @Volatile var waiting = false
        private set
    private var delivery: CmafHttpReader.Response? = null
    @Volatile var promoted = false
        private set

    @Synchronized fun begin(uri: Uri, scope: Any, bytes: Pair<Long,Long>? = null): Boolean {
        if (url != null || done.count == 0L) return false
        url = uri.toString()
        network = scope
        range = bytes
        return true
    }

    @Synchronized fun promote(expected: String): Boolean {
        if (url != expected || promoted) return false
        promoted = true
        return true
    }

    private var copying = false
    fun finish(response: CmafHttpReader.Response?, scope: Any?) {
        val source = synchronized(this) {
            if (done.count == 0L || copying) return
            val requested = range
            if (retired || !promoted || response == null || response.uri.toString() != url || scope != network ||
                response.bytes.size !in 1..512*1024 ||
                (requested != null && (requested.first < 0L ||
                    (requested.second != -1L && requested.second != response.bytes.size.toLong()))) ||
                (response.metadataFreshness != ArchiveResponseFreshness.Outcome.FRESH &&
                    response.metadataFreshness != ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)) {
                retire()
                return
            }
            copying = true
            response
        }
        // Copies and memory accounting must not block withdrawal. The original
        // remains owned by the producer until finish returns.
        var charge: CmafHttpReader.ReadCharge? = null
        var copy: ByteArray? = null
        var handedOff = false
        try {
            if (trackDelivery) charge = CmafHttpReader.ReadCharge()
            charge?.add(source.bytes.size)
            copy = source.bytes.copyOf()
            val candidate = CmafHttpReader.Response(source.uri, copy, 0L,
                source.metadataTtlMs, charge, source.metadataExpiresAtMs, source.metadataFreshness,
                source.snapshotUntilMs)
            synchronized(this) {
                if (!retired) {
                    delivery = candidate
                    handedOff = true
                    done.countDown()
                }
            }
        } finally {
            if (!handedOff) {
                retire()
                copy?.fill(0)
                charge?.close()
            }
        }
    }

    // Reaching this object requires the exact foreground receipt.
    // Apply can race a picker worker between two HTTP requests.
    private fun promoteActiveFor(uri:Uri,scope:Any,bytes:Pair<Long,Long>?) =
        network == scope && range == bytes && promote(uri.toString())

    fun join(uri: Uri, scope: Any, timeoutMs: Long, bytes: Pair<Long,Long>? = null,
             deferBusy: Boolean = false): CmafHttpReader.Response? {
        val started = System.nanoTime()
        synchronized(this) {
            if (retired || (!promoted && !promoteActiveFor(uri,scope,bytes)) || waiting || url != uri.toString() || network != scope || range != bytes) return null
            waiting = true
        }
        try {
            val remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L)) -
                (System.nanoTime() - started).coerceAtLeast(0L)
            if (remaining > 0L) done.await(remaining,TimeUnit.NANOSECONDS)
        } catch (interrupted: InterruptedException) {
            synchronized(this) { waiting = false; retire() }
            Thread.currentThread().interrupt()
            throw interrupted
        }
        // Completion may race the timeout. Claim or revoke under one monitor
        // so a late producer cannot publish to a detached subscriber.
        return synchronized(this) {
            waiting = false
            val result = delivery
            val active = done.count != 0L
            delivery = null
            retire()
            // This subscription timed out while its exact upstream was
            // still active. Defer this candidate instead of opening a second
            // socket behind it. A terminal decline may still fall back.
            if (deferBusy && active) throw ArchiveVodMediaException("Archive metadata producer still active", true)
            result
        }
    }
}
