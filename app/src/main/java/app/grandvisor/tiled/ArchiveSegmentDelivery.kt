package app.grandvisor.tiled

/**
 * Shared foreground/prefetch delivery path for clear archive HEVC.
 * Cache ownership is protected by cacheLock; the single-flight coordinator never holds it
 * during network capture or CMAF composition. No secondary decoder is created here.
 */
internal class ArchiveSegmentDelivery(
    private val cache: BoundedArchiveFragmentCache,
    private val cacheLock: Any,
    private val production: ArchiveSegmentSingleFlight,
    private val checkOpen: () -> Unit,
    private val composeAndPublish: (Int) -> Unit,
    private val onCancelledWarmupRecovery: (Int) -> Unit = {},
    private val onEvictionRace: (Int, Int) -> Unit = { _, _ -> },
    private val composeAndPublishAt: ((Int, Long) -> Unit)? = null,
    private val nowNs: () -> Long = System::nanoTime,
    private val composeAndPublishOwned: ((Int, Long, app.grandvisor.OptionalGroupReceipt?) -> Unit)? = null,
    private val generationOf:()->Long={0L},
    private val composeAndPublishScoped:((Int,Long,app.grandvisor.OptionalGroupReceipt?,Long,
                                         app.grandvisor.CameraDecision.Transfer?)->Unit)?=null,
) {
    companion object {
        // One initial publication plus two retries. Never recompose forever under cache churn.
        const val MAX_EVICTION_RETRIES = 2
        const val MAX_CANCELLED_PREFETCH_RECOVERIES = 1
    }

    private enum class Lookup {
        FOREGROUND_HIT, FOREGROUND_MISS, WARMUP_HIT, WARMUP_MISS, RECOVERY_ATTEMPTED, RECOVERY_EXHAUSTED
    }
    private val lookups = java.util.concurrent.atomic.AtomicLongArray(Lookup.entries.size)

    fun lookupTotals(): Map<String, Long> =
        Lookup.entries.associate { it.name to lookups.get(it.ordinal) }

    private fun readCopy(number: Int): ByteArray? = synchronized(cacheLock) {
        checkOpen()
        cache.readCopy(number)
    }

    private fun readLease(number: Int): ArchiveFragmentLease? = synchronized(cacheLock) {
        checkOpen()
        cache.readLease(number)
    }

    private fun contains(number: Int): Boolean = synchronized(cacheLock) {
        checkOpen()
        cache.contains(number)
    }

    fun obtain(number: Int, copyForCaller: Boolean, owner: app.grandvisor.OptionalGroupReceipt? = null,
               current: () -> Boolean = { true }): ByteArray? =
        if (copyForCaller) obtainInternal(number, true, ::readCopy, current, owner) { it.fill(0) }
        else {
            obtainInternal(number, false, { if (contains(it)) Unit else null }, current, owner)
            null
        }

    /** Preflight proves availability without manufacturing a second media payload. */
    fun prove(number: Int, entry: app.grandvisor.CameraDecision.Transfer? = null) {
        obtainInternal(number, true, { if (contains(it)) Unit else null }, entry = entry)
    }

    fun obtainLease(number: Int, loaderOwnsRetry: Boolean = false,
                    entry: app.grandvisor.CameraDecision.Transfer? = null,
                    current: () -> Boolean = { true }): ArchiveFragmentLease =
        obtainInternal(number, true, ::readLease, current, loaderOwnsRetry = loaderOwnsRetry, entry = entry) { it.close() }

    private fun <T : Any> obtainInternal(number: Int, foreground: Boolean, acquire: (Int) -> T?,
                                          current: () -> Boolean = { true }, owner: app.grandvisor.OptionalGroupReceipt? = null,
                                          loaderOwnsRetry: Boolean = false,
                                          entry: app.grandvisor.CameraDecision.Transfer? = null,
                                          discard: (T) -> Unit = {}): T {
        val generation=generationOf()
        fun currentGeneration()=current()&&generationOf()==generation
        fun checkCurrent() { if (!currentGeneration()) throw ArchiveWarmupCancelledException() }
        fun acquireCurrent(): T? {
            checkCurrent()
            val result = acquire(number) ?: return null
            if (!currentGeneration()) {
                discard(result)
                throw ArchiveWarmupCancelledException()
            }
            return result
        }
        val requestedAt = nowNs()
        var evictionRetries = 0
        var cancelledRecoveries = 0
        var networkRecoveries = 0
        var initialLookup = true
        while (true) {
            val retained = acquireCurrent()
            if (initialLookup) {
                val metric = if (foreground) {
                    if (retained != null) Lookup.FOREGROUND_HIT else Lookup.FOREGROUND_MISS
                } else {
                    if (retained != null) Lookup.WARMUP_HIT else Lookup.WARMUP_MISS
                }
                lookups.incrementAndGet(metric.ordinal)
                initialLookup = false
            }
            if (retained != null) return retained
            try {
                production.runCurrent(number, owner, generation, ::currentGeneration,
                    { ArchiveFetchDeadline.remainingNs(requestedAt, nowNs()) }) {
                    checkCurrent()
                    if (!contains(number)) {
                        if (ArchiveFetchDeadline.remainingNs(requestedAt, nowNs()) == 0L) {
                            throw ArchiveVodMediaException("Archive recovery deadline expired", true,
                                java.util.concurrent.TimeoutException())
                        }
                        if(composeAndPublishScoped!=null) composeAndPublishScoped.invoke(number,requestedAt,owner,generation,entry)
                        else if (composeAndPublishOwned != null) composeAndPublishOwned.invoke(number, requestedAt, owner)
                        else if (composeAndPublishAt != null) composeAndPublishAt.invoke(number, requestedAt)
                        else composeAndPublish(number)
                    }
                }
            } catch (cancelled: ArchiveWarmupCancelledException) {
                if (!currentGeneration() || !foreground || Thread.currentThread().isInterrupted ||
                    ++cancelledRecoveries > MAX_CANCELLED_PREFETCH_RECOVERIES) throw cancelled
                onCancelledWarmupRecovery(number)
                continue
            } catch (error: ArchiveVodMediaException) {
                // The installed Media3 loader already owns group retry and backoff.
                if (loaderOwnsRetry) throw error
                // Replay the complete independently validated fragment only once.
                // Never retry cancellation, TLS/HTTP authorization or protocol failure.
                val eligible = ArchiveSegmentNetworkRecovery.eligible(error)
                if (foreground && currentGeneration() && !Thread.currentThread().isInterrupted && eligible &&
                    (networkRecoveries >= 1 || ArchiveFetchDeadline.remainingNs(requestedAt, nowNs()) == 0L)) {
                    lookups.incrementAndGet(Lookup.RECOVERY_EXHAUSTED.ordinal)
                    throw error
                }
                if (!foreground || !currentGeneration() || Thread.currentThread().isInterrupted || !eligible) throw error
                networkRecoveries++
                lookups.incrementAndGet(Lookup.RECOVERY_ATTEMPTED.ordinal)
                continue
            }

            // Atomically acquire ownership after publication. An eviction may
            // race with production, but can never zero a successfully leased read.
            acquireCurrent()?.let { return it }
            if (evictionRetries >= MAX_EVICTION_RETRIES) {
                throw ArchiveVodMediaException(
                    "Archive segment $number repeatedly evicted during delivery",
                    retryable = foreground
                )
            }
            evictionRetries++
            onEvictionRace(number, evictionRetries)
        }
    }
}

internal enum class ArchiveWarmupStopReason { CANCELLED, FAILED }

/** Classify without logging exception messages, URLs, tokens or Widevine information. */
internal object ArchiveWarmupFailurePolicy {
    fun classify(error: Exception, closed: Boolean, interrupted: Boolean): ArchiveWarmupStopReason {
        if (closed || interrupted) return ArchiveWarmupStopReason.CANCELLED
        val causes = generateSequence(error as Throwable) { it.cause }.take(8).toList()
        // SocketTimeoutException inherits InterruptedIOException, but indicates a real
        // transport failure and must remain visible to recovery and diagnostics.
        if (causes.any { it is java.net.SocketTimeoutException }) return ArchiveWarmupStopReason.FAILED
        return if (causes.any { it is ArchiveWarmupCancelledException ||
                it is InterruptedException || it is java.util.concurrent.CancellationException ||
                it is java.io.InterruptedIOException }) ArchiveWarmupStopReason.CANCELLED
        else ArchiveWarmupStopReason.FAILED
    }
}


/** Retry only real transient socket reads, not malformed data or access failures. */
internal object ArchiveSegmentNetworkRecovery {
    fun eligible(error: ArchiveVodMediaException): Boolean {
        if (!error.retryable) return false
        val causes=generateSequence(error as Throwable){it.cause}.take(12).toList()
        // Admission did not reach a socket. Returning to the shared Media3
        // retry policy avoids a second immediate per-group admission wait.
        if(causes.any{it is app.grandvisor.OriginAdmissionException ||
            it is app.grandvisor.NativeMediaAdmissionException ||
            it is PermanentCaptureException || it is javax.net.ssl.SSLException ||
            it is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ||
            it is java.util.concurrent.CancellationException ||
            (it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException)})return false
        return causes.any{it is java.net.SocketTimeoutException || it is java.net.SocketException ||
            it is java.io.EOFException || it is java.util.concurrent.TimeoutException}
    }
}
