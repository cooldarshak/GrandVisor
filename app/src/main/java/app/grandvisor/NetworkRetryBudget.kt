package app.grandvisor

import androidx.media3.common.C
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.net.UnknownHostException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource

/** Only transient network errors. Leave DRM, parser, authorization, HTTP
 * fallback and all local source semantics with the existing Media3 policies. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object NetworkRetryBudget {
    /** These categories report the actual observed boundary, not a guessed
     * socket request count. Retry eligibility is kept separate for A2-03. */
    enum class Failure {
        ORIGIN_ADMISSION_DEADLINE, ORIGIN_ADMISSION_CAPACITY, ORIGIN_SPECULATIVE_DEFERRED,
        NATIVE_ADMISSION, NATIVE_RUNTIME, NATIVE_REJECTED, NATIVE_TRANSPORT_IO, NATIVE_IO_UNKNOWN, ADMISSION_CANCELLED, CANCELLED, HTTP_RESPONSE,
        PARSER, LOCAL_RESOURCE, DNS, CONNECT, SOCKET_TIMEOUT, TRUNCATED_BODY, OTHER
    }

    fun classify(error:Throwable):Failure {
        val chain=generateSequence(error){it.cause}.take(16).toList()
        if(chain.any{it is HttpDataSource.InvalidResponseCodeException})return Failure.HTTP_RESPONSE
        if(chain.any{it is ParserException})return Failure.PARSER
        if(chain.any{it is FileNotFoundException})return Failure.LOCAL_RESOURCE
        if(chain.any{it is OriginAdmissionCancelledException})return Failure.ADMISSION_CANCELLED
        if(chain.any{it is OriginSpeculativeOverloadException})return Failure.ORIGIN_SPECULATIVE_DEFERRED
        if(chain.any{it is InterruptedException || it is java.util.concurrent.CancellationException ||
                (it is InterruptedIOException && it !is SocketTimeoutException)})return Failure.CANCELLED
        chain.filterIsInstance<OriginAdmissionException>().firstOrNull()?.let {
            return when(it.reason){
                OriginAdmissionReason.DEADLINE->Failure.ORIGIN_ADMISSION_DEADLINE
                OriginAdmissionReason.SPECULATIVE_RECOVERY,OriginAdmissionReason.SPECULATIVE_CAPACITY->Failure.ORIGIN_SPECULATIVE_DEFERRED
                else->Failure.ORIGIN_ADMISSION_CAPACITY
            }
        }
        if(chain.any{it is NativeMediaAdmissionException})return Failure.NATIVE_ADMISSION
        if(chain.any{it is NativeMediaRuntimeException})return Failure.NATIVE_RUNTIME
        if(chain.any{it is NativeMediaRejectedException})return Failure.NATIVE_REJECTED
        if(chain.any{it is NativeMediaTransportIOException})return Failure.NATIVE_TRANSPORT_IO
        if(chain.any{it is NativeMediaUnknownIOException})return Failure.NATIVE_IO_UNKNOWN
        if(chain.any{it is OriginTruncatedBodyException})return Failure.TRUNCATED_BODY
        return when {
            chain.any{it is UnknownHostException}->Failure.DNS
            chain.any{it is ConnectException}->Failure.CONNECT
            chain.any{it is SocketTimeoutException}->Failure.SOCKET_TIMEOUT
            else->Failure.OTHER
        }
    }

    fun isTransportFailure(error:Throwable):Boolean = isTransportFailure(classify(error))
    fun isTransportFailure(failure:Failure):Boolean = when(failure){
        Failure.DNS,Failure.CONNECT,Failure.SOCKET_TIMEOUT,Failure.TRUNCATED_BODY,Failure.NATIVE_TRANSPORT_IO->true
        else->false
    }

    fun isTransient(error: Throwable): Boolean = when(classify(error)){
        Failure.DNS,Failure.CONNECT,Failure.SOCKET_TIMEOUT,Failure.TRUNCATED_BODY,Failure.NATIVE_TRANSPORT_IO,
        Failure.ORIGIN_ADMISSION_DEADLINE,Failure.ORIGIN_ADMISSION_CAPACITY->true
        // Legacy speculative recovery ConnectException was retryable; explicit
        // CDN overload was an InterruptedIOException. Preserve both contracts.
        Failure.ORIGIN_SPECULATIVE_DEFERRED->generateSequence(error){it.cause}.take(16)
            .any{it is OriginAdmissionException}
        else->false
    }

    fun delayFor(error: Throwable, count: Int): Long? {
        if (!isTransient(error)) return null
        if (count >= 9) return C.TIME_UNSET
        return (1_000L shl (count - 1).coerceIn(0, 4)).coerceAtMost(16_000L)
    }

    /** Use the actual failed provider request, never the synthetic composed
     * MPD URI. Only a normalized origin is retained, with no URL/query/header. */
    fun originOf(uri:android.net.Uri?):String? {
        val scheme=uri?.scheme?.lowercase(java.util.Locale.ROOT) ?: return null
        val host=uri.host?.lowercase(java.util.Locale.ROOT) ?: return null
        if(scheme!="http"&&scheme!="https")return null
        val port=if(uri.port!=-1)uri.port else if(scheme=="https")443 else 80
        return "$scheme://$host:$port"
    }

    fun upstreamOrigin(error:Throwable):String? {
        val chain=generateSequence(error){it.cause}.take(16).toList()
        return chain.filterIsInstance<OriginAdmissionException>().firstNotNullOfOrNull{it.originKey}
            ?:chain.filterIsInstance<OriginTruncatedBodyException>().firstOrNull()?.originKey
            ?:chain.filterIsInstance<HttpDataSource.HttpDataSourceException>()
                .asReversed().firstNotNullOfOrNull{originOf(it.dataSpec.uri)}
    }

    fun reserveShared(delay:Long,taskId:Long,error:Throwable,fallback:android.net.Uri?=null):Long {
        if(delay==C.TIME_UNSET)return delay
        val origin=upstreamOrigin(error)?:originOf(fallback)?:return delay
        val observed=DefaultNetworkEpoch.observe()
        return SharedOriginRetrySlots.process.reserve(origin,delay,observed.snapshot.generation,
            taskId,observed.sequence)?:C.TIME_UNSET
    }

    /** Media3 assigns each load a process-unique task ID. Dephase concurrent
     * feed retries without retaining tasks, scheduling jobs, or extending the
     * existing per-load time/count budget. Keep the earliest retry at 1s. */
    fun staggeredDelayFor(error: Throwable, count: Int, taskId: Long): Long? {
        val base = delayFor(error, count) ?: return null
        if (base == C.TIME_UNSET) return base
        val offset = Math.floorMod(taskId, 16L) * 50L
        return if (base >= 16_000L) base - offset else base + offset
    }
}

/**
 * Bound reserved retry deadlines across all Media3 policies and replacement task
 * IDs sharing an origin. No sockets, coroutine jobs, credentials or callbacks
 * are retained. Concluded tasks release future reservations; already-due slots
 * retain their short spacing guard. Expiry also bounds abandoned reservations.
 * This is deadline admission, not a guarantee about OS dispatch, initial
 * requests or one-probe recovery.
 */
internal class SharedOriginRetrySlots(
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val spacingMs: Long = 250L,
    private val horizonMs: Long = 30_000L,
    private val maxOrigins: Int = 32,
) {
    private data class Slot(val due: Long, val taskId: Long?)
    private val slots = linkedMapOf<String, MutableList<Slot>>()
    private var networkHandle: Long? = null
    private var latestNetworkObservation = Long.MIN_VALUE

    private fun prune(now: Long) {
        slots.values.forEach { list -> list.removeAll { it.due + spacingMs <= now } }
        slots.entries.removeAll { it.value.isEmpty() }
    }

    @Synchronized fun conclude(taskId: Long) {
        val now = nowMs()
        prune(now)
        // A retry whose deadline passed may already be on the wire. Preserve
        // the spacing guard for that slot, but release cancelled future slots.
        slots.values.forEach { list -> list.removeAll { it.taskId == taskId && it.due > now } }
        slots.entries.removeAll { it.value.isEmpty() }
    }

    // The process default-network callback clears old reservations even
    // when every loader is sleeping. Sequence fencing also covers unknown
    // transitions, because its generation is an explicit opaque epoch.
    @Synchronized fun networkChanged(observedNetwork:Long,sequence:Long) {
        observeNetwork(observedNetwork,sequence)
    }

    private fun observeNetwork(observedNetwork:Long?,observedSequence:Long?) {
        val fresh=observedSequence==null||observedSequence>latestNetworkObservation
        if(fresh&&observedSequence!=null)latestNetworkObservation=observedSequence
        if(fresh&&observedNetwork!=null&&networkHandle!=observedNetwork){
            slots.clear();networkHandle=observedNetwork
        }
    }

    @Synchronized fun reserve(origin: String, baseDelay: Long, observedNetwork: Long? = null,
                              taskId: Long? = null, observedSequence: Long? = null): Long? {
        observeNetwork(observedNetwork,observedSequence)
        require(baseDelay >= 0L)
        require(spacingMs > 0L)
        val now = nowMs()
        prune(now)
        if (origin !in slots && slots.size >= maxOrigins) return null
        // Keep already scheduled slots fixed: only reclaim the tail, not holes
        // that would require changing another Media3 loader's posted deadline.
        val next = slots[origin]?.lastOrNull()?.let { it.due + spacingMs } ?: now
        val due = maxOf(now + baseDelay, next)
        if (due - now > horizonMs) return null
        slots.getOrPut(origin) { mutableListOf() }.add(Slot(due, taskId))
        return due - now
    }
    companion object {
        val process = SharedOriginRetrySlots()
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class BoundedMediaNetworkRetryPolicy(private val context: android.content.Context? = null) : DefaultLoadErrorHandlingPolicy() {
    init { DefaultNetworkEpoch.configure(context) }
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val delay = NetworkRetryBudget.staggeredDelayFor(info.exception, info.errorCount, info.loadEventInfo.loadTaskId)
            ?: return super.getRetryDelayMsFor(info)
        return NetworkRetryBudget.reserveShared(delay,info.loadEventInfo.loadTaskId,info.exception,info.loadEventInfo.uri)
    }

    override fun onLoadTaskConcluded(loadTaskId: Long) {
        SharedOriginRetrySlots.process.conclude(loadTaskId)
        super.onLoadTaskConcluded(loadTaskId)
    }
}
