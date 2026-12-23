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

    @Synchronized fun finish(response: CmafHttpReader.Response?, scope: Any?) {
        if (done.count == 0L) return
        try {
            if (!retired && promoted && response != null && response.uri.toString() == url && scope == network &&
                response.bytes.size in 1..512*1024 &&
                (response.metadataFreshness == ArchiveResponseFreshness.Outcome.FRESH ||
                    response.metadataFreshness == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)) {
                val charge = if (trackDelivery) CmafHttpReader.ReadCharge() else null
                try {
                    charge?.add(response.bytes.size)
                    delivery = CmafHttpReader.Response(response.uri, response.bytes.copyOf(), 0L,
                        response.metadataTtlMs, charge, response.metadataExpiresAtMs, response.metadataFreshness,
                        response.snapshotUntilMs)
                } catch (failure: Throwable) {
                    charge?.close()
                    throw failure
                }
            }
        } finally {
            if (delivery == null) retire() else done.countDown()
        }
    }

    // Reaching this object requires the exact foreground receipt.
    // Apply can race a picker worker between two HTTP requests.
    private fun promoteActiveFor(uri:Uri,scope:Any,bytes:Pair<Long,Long>?) =
        network == scope && range == bytes && promote(uri.toString())

    fun join(uri: Uri, scope: Any, timeoutMs: Long, bytes: Pair<Long,Long>? = null): CmafHttpReader.Response? {
        synchronized(this) {
            if (retired || (!promoted && !promoteActiveFor(uri,scope,bytes)) || waiting || url != uri.toString() || network != scope || range != bytes) return null
            waiting = true
        }
        try {
            if (!done.await(timeoutMs,TimeUnit.MILLISECONDS)) return null
            synchronized(this) { return delivery.also { delivery = null } }
        } finally {
            synchronized(this) {
                waiting = false
                retire()
            }
        }
    }
}
