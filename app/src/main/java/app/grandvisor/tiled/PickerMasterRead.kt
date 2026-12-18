package app.grandvisor.tiled

import android.net.Uri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One picker receipt, one active manifest request, one foreground consumer.
 * Registration must precede completion. No completed response is offered for
 * a later lookup, even within the same playback session. */
internal class PickerMasterRead {
    private var url: String? = null
    private var network: Any? = null
    private val done = CountDownLatch(1)
    @Volatile var waiting = false
        private set
    private var delivery: CmafHttpReader.Response? = null
    @Volatile var promoted = false
        private set

    @Synchronized fun begin(uri: Uri, scope: Any): Boolean {
        if (url != null || done.count == 0L) return false
        url = uri.toString()
        network = scope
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
            if (waiting && response != null && response.uri.toString() == url && scope == network &&
                response.bytes.size in 1..512*1024 &&
                (response.metadataFreshness == ArchiveResponseFreshness.Outcome.FRESH ||
                    response.metadataFreshness == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)) {
                delivery = CmafHttpReader.Response(response.uri, response.bytes.copyOf(), 0L,
                    response.metadataTtlMs, null, response.metadataExpiresAtMs, response.metadataFreshness)
            }
        } finally {
            url = null
            network = null
            done.countDown()
        }
    }

    fun join(uri: Uri, scope: Any, timeoutMs: Long): CmafHttpReader.Response? {
        synchronized(this) {
            if (!promoted || waiting || url != uri.toString() || network != scope) return null
            waiting = true
        }
        try {
            if (!done.await(timeoutMs,TimeUnit.MILLISECONDS)) return null
            synchronized(this) { return delivery.also { delivery = null } }
        } finally {
            synchronized(this) {
                waiting = false
                delivery?.bytes?.fill(0)
                delivery = null
            }
        }
    }
}
