package app.grandvisor

import android.content.Context
import android.net.Uri
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.cronet.CronetDataSource
import com.google.android.gms.net.CronetProviderInstaller
import com.google.android.gms.tasks.Tasks
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import org.chromium.net.CronetProvider
import org.chromium.net.RequestFinishedInfo
import org.chromium.net.CronetEngine
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal interface PlanRHttpStatus {
    fun planRResponseCode(): Int
    fun planRProviderFailure(): NetworkRetryBudget.Failure? = null
}

/** Media3 can leave its response future on interruption before it takes ownership of the body. */
internal class MediaResponseCall(private val delegate: Call,
    private val admission: MediaPrerequisiteDispatch.Admission? = null) : Call by delegate {
    private val lock = Any()
    private var pendingBody: okhttp3.ResponseBody? = null
    private var handedOff = false

    override fun enqueue(callback: Callback) {
        try { delegate.enqueue(wrap(callback)) } finally { admission?.submitted?.invoke() }
    }
    private fun wrap(callback: Callback) = object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            callback.onFailure(this@MediaResponseCall, e)
        }

        override fun onResponse(call: Call, response: Response) {
            val cancelled = synchronized(lock) {
                delegate.isCanceled().also { if (!it && !handedOff) pendingBody = response.body }
            }
            if (cancelled) {
                response.body?.close()
                callback.onFailure(this@MediaResponseCall, IOException("Cancelled media response"))
            } else {
                callback.onResponse(this@MediaResponseCall, response)
            }
        }
    }

    override fun cancel() {
        admission?.submitted?.invoke()
        delegate.cancel()
        synchronized(lock) { pendingBody.also { pendingBody = null } }?.close()
    }

    fun endOpen() = synchronized(lock) {
        admission?.submitted?.invoke()
        handedOff = true
        pendingBody = null
    }

    override fun clone(): Call = MediaResponseCall(delegate.clone())
}

/** Media GET/HEAD only, no login, license, receiver authentication or API changes.
 * A trial is attached at open, not at close, so late requests cannot change
 * another trial's statistics. One bounded provider is created on explicit opt-in. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object PlanRMediaTransport {
    @Volatile private var context:Context?=null
    fun configure(value:Context?){if(value!=null){context=value.applicationContext;DefaultNetworkEpoch.configure(value)}}
    fun context()=context
    private fun durationUs(start: Long, end: Long): Long =
        if (start > 0L && end >= start) (end - start) / 1_000L else -1L

    private class Marker(
        val connections: PlanSConnectionEvents? = null,
        val sample: PlanVTransportAttempt.Request? = null,
        val recoveryRequestId: Long? = null,
        val role: PlanVRequestRole = PlanVRequestRole.UNCLASSIFIED,
        val optionalReceipt: OptionalGroupReceipt? = null,
    ) {
        @Volatile var protocol="unknown"
        @Volatile var activeHttp2 = false
        @Volatile var prerequisiteSlot = false
        @Volatile var provider="UNCONFIRMED"
        @Volatile var fallback=false
        @Volatile var callFailure: IOException? = null
        @Volatile var callCancelled=false
        val callFailed get() = callFailure != null
        @Volatile var requestHeadersSent=false
        @Volatile var okHttpEventsObserved=false
        @Volatile var connectionEventsObserved=false
        @Volatile var directNetworkBody = false
        @Volatile var responseHeadersSeen=false
        @Volatile var dnsStartNs = 0L
        @Volatile var dnsEndNs = 0L
        @Volatile var connectStartNs = 0L
        @Volatile var connectEndNs = 0L
        @Volatile var tlsStartNs = 0L
        @Volatile var tlsEndNs = 0L
        @Volatile var clientAcquireUs = -1L
        @Volatile var requestHeadersNs=0L
        @Volatile var responseObservedNs=0L
        @Volatile var responseEvidence="UNKNOWN"
        @Volatile var h3Advertised=false
        @Volatile var requestedH3=false
        var attestArchiveSelectors = false
        var expectedArchiveRange: String? = null
        @Volatile var boundArchiveSelectors: Set<String> = emptySet()
    }
    private val diagnosticSequence=java.util.concurrent.atomic.AtomicLong(0L)
    private class OrdinaryPools {
        private val h1 = lazy { client(listOf(Protocol.HTTP_1_1)) }
        private val h2 = lazy {
            val start = System.nanoTime()
            client(listOf(Protocol.HTTP_2,Protocol.HTTP_1_1)).also {
                if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                    "MEDIA_CLIENT_INIT elapsedUs=${(System.nanoTime()-start)/1000L}")
            }
        }
        val http1 get() = h1.value
        val http2 get() = h2.value
        val prerequisites by lazy { MediaPrerequisiteDispatch(http2) }
        fun retire() {
            if (h1.isInitialized()) h1.value.connectionPool.evictAll()
            if (h2.isInitialized()) h2.value.connectionPool.evictAll()
        }
    }
    private data class PoolScope(val network: Long?, val generation: Long, val authorization: Long)
    private val authorizationEpoch = java.util.concurrent.atomic.AtomicLong()
    private var poolScope: PoolScope? = null
    private var ordinaryPools = OrdinaryPools()
    /** Called on account/platform changes, without holding the UI looper on
     * provider construction. The next loader also checks the new epoch. */
    fun authorizationChanged() { authorizationEpoch.incrementAndGet() }
    @Synchronized private fun scopedPools(): OrdinaryPools {
        val observed = DefaultNetworkEpoch.snapshot()
        // Unknown has its own stable generation. It cannot reuse a previously
        // known pool; repeated unknown observations retain ordinary resilience.
        val scope = PoolScope(observed.handle.takeIf { observed.known }, observed.generation, authorizationEpoch.get())
        if (poolScope != scope) {
            val old = ordinaryPools
            ordinaryPools = OrdinaryPools()
            if (poolScope != null) {
                old.retire()
                comparedPools?.second?.retire()
                comparedPools = null
                retireNative()
                retireHttp3()
            }
            poolScope = scope
        }
        return ordinaryPools
    }
    fun refreshScope() { scopedPools() }

    /** Initialise provider classes on the login IO worker. No request, host,
     * credentials or connection is created. open() still checks the current
     * network, authorisation generation and comparison owner independently. */
    fun preparePlaybackClient() {
        val pools = scopedPools()
        if (PlanRProduction.current != null) return
        try {
            pools.http2
        } catch (failure: Exception) {
            // Kotlin lazy retries initialization on demand.
            android.util.Log.w("PitwallPlayback", "CLIENT_PREPARE_DECLINED type=${failure.javaClass.simpleName}")
        }
    }
    private data class MetadataScope(val network: Long, val generation: Long, val authorization: Long, val trial: Long?)
    /** Only perform this check at an optional metadata lookup/publication boundary. */
    fun metadataCacheScope(): Any? {
        val observed = DefaultNetworkEpoch.snapshot()
        val network = observed.handle?.takeIf { observed.known && it != 0L } ?: return null
        return MetadataScope(network, observed.generation, authorizationEpoch.get(), PlanRProduction.current?.id)
    }

    private var comparedPools: Pair<PlanRProduction.Trial, OrdinaryPools>? = null

    /** Each comparison gets a new cold application pool. Ordinary playback retains its own pool. */
    @Synchronized fun beginComparison(owner: PlanRProduction.Trial) {
        check(owner.comparison != null && PlanRProduction.current === owner)
        scopedPools()
        retireComparison()
        comparedPools = owner to OrdinaryPools()
    }

    @Synchronized fun retireComparison() {
        comparedPools?.second?.retire()
        comparedPools = null
        retireNative()
        retireHttp3()
    }

    @Synchronized private fun poolsFor(trial: PlanRProduction.Trial?): OrdinaryPools {
        val normal = scopedPools()
        if (trial?.comparison == null) return normal
        return comparedPools?.takeIf { it.first === trial }?.second
            ?: throw IOException("Transport comparison retired")
    }
    private fun client(protocols:List<Protocol>)=OkHttpClient.Builder()
        .protocols(protocols).connectTimeout(8,TimeUnit.SECONDS).readTimeout(8,TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(3,30,TimeUnit.SECONDS))
        .followSslRedirects(false)
        .eventListenerFactory { call ->
            val marker = call.request().tag(Marker::class.java)
            val events = marker?.connections
            if (events != null) marker?.connectionEventsObserved = true
            if (marker == null) okhttp3.EventListener.NONE else object : okhttp3.EventListener() {
                private val observeRequest = events != null || marker.recoveryRequestId != null
                init { marker.okHttpEventsObserved = observeRequest }
                override fun requestHeadersEnd(call: Call, request: okhttp3.Request) {
                    if (!observeRequest) return
                    marker.requestHeadersSent = true
                    marker.requestHeadersNs = SystemClock.elapsedRealtimeNanos()
                }
                override fun callFailed(call: Call, ioe: IOException) {
                    marker.callCancelled = call.isCanceled()
                    marker.callFailure = ioe
                }
                override fun dnsStart(call: Call, domainName: String) {
                    events?.dnsStarted()
                    marker.dnsStartNs = SystemClock.elapsedRealtimeNanos()
                    marker.sample?.dnsStartNs = marker.dnsStartNs
                }
                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) {
                    marker.dnsEndNs = SystemClock.elapsedRealtimeNanos()
                    marker.sample?.dnsEndNs = marker.dnsEndNs
                }
                override fun secureConnectStart(call: Call) {
                    marker.tlsStartNs = SystemClock.elapsedRealtimeNanos()
                    marker.sample?.tlsStartNs = marker.tlsStartNs
                }
                override fun responseHeadersEnd(call:Call,response:okhttp3.Response){
                    if (!observeRequest) return
                    marker.responseHeadersSeen=true;marker.responseObservedNs=SystemClock.elapsedRealtimeNanos()
                    marker.responseEvidence="OKHTTP_CALLBACK";marker.sample?.headersNs=marker.responseObservedNs
                }
                override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                    events?.connectStarted()
                    marker.connectStartNs = SystemClock.elapsedRealtimeNanos()
                    marker.sample?.connectStartNs = marker.connectStartNs
                }
                override fun connectEnd(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: Protocol?) {
                    events?.connectCompleted()
                    marker.connectEndNs = SystemClock.elapsedRealtimeNanos()
                    marker.sample?.connectEndNs = marker.connectEndNs
                }
                override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) {
                    if (handshake == null) return
                    events?.tlsCompleted()
                    marker.tlsEndNs = SystemClock.elapsedRealtimeNanos()
                    marker.sample?.tlsEndNs = marker.tlsEndNs
                }
                override fun connectionAcquired(call:Call,connection:okhttp3.Connection){
                    marker.activeHttp2 = connection.protocol() == Protocol.HTTP_2
                    events?.acquired()
                    marker?.sample?.let { it.acquiredConnectionWithoutConnect = it.connectStartNs == 0L }
                }
                override fun connectionReleased(call: Call, connection: okhttp3.Connection) {
                    marker.activeHttp2 = false
                }
            }
        }
        .addNetworkInterceptor{chain->
            val original=chain.call().request()
            val next=chain.request()
            if(!PlanRCronetGuard.sameHttpsOrigin(original.url.toString(),next.url.toString()))
                throw IOException("Plan R cross-origin or insecure redirect refused")
            val response=chain.proceed(next)
            next.tag(Marker::class.java)?.let { marker ->
                marker.protocol = response.protocol.toString()
                marker.directNetworkBody = next.method == "GET" && (response.code == 200 || response.code == 206)
                marker.boundArchiveSelectors = if (marker.attestArchiveSelectors && response.isSuccessful &&
                    response.header("Vary") != null && next.headers.values("Accept-Encoding") == listOf("identity")) {
                    app.grandvisor.tiled.ArchiveResponseFreshness.attestNativeSelectors(
                        next.headers::values, marker.expectedArchiveRange)
                } else emptySet()
            }
            response
        }.build()

    private class Provider(val engine:CronetEngine,val callbacks:ExecutorService,val trial:PlanRProduction.Trial?,val lease:MediaProviderRetirementSlots.Lease){
        var readers=0
        var retiring=false
    }
    // Cronet can deliver final callbacks asynchronously after shutdown returns.
    // Keep one bounded process-owned executor instead of retiring it with each engine.
    private val cronetCallbacks by lazy {
        Executors.newFixedThreadPool(2){r->Thread(r,"PitwallPlanRQuic").apply{isDaemon=true}}
    }
    private val providerSlots=MediaProviderRetirementSlots()
    internal fun unretiredCronetOwners() = providerSlots.activeOwners()
    private val retirementExecutor by lazy {
        Executors.newSingleThreadExecutor{r->Thread(r,"PitwallPlanRQuicRetire").apply{isDaemon=true}}
    }
    private val lock=Any()
    private var provider:Provider?=null
    /** Called off main. Play Services provider is optional on TV. No Java fallback
     * is ever mislabeled as QUIC; unavailable is recorded explicitly. */
    fun prepareHttp3(value:Context):Boolean{
        configure(value)
        val scoped = scopedPools()
        val trial = PlanRProduction.current
        if(trial?.transportProfile?.cronet!=true)return false
        synchronized(lock){if(provider?.trial===trial && provider!=null)return true}
        retireHttp3()
        val lease=providerSlots.reserve()?:run{
            android.util.Log.w("PitwallPlanR","CRONET_ADMISSION_FULL owners=${providerSlots.activeOwners()}")
            return false
        }
        fun engine(): CronetEngine? {
            val selected = trial?.transportProfile ?: return null
            // Matched native provider for the H2 control and H3 candidate. The Java fallback is ineligible.
            val eligible = CronetProvider.getAllProviders(value.applicationContext)
                .filter { it.isEnabled && it.name != CronetProvider.PROVIDER_NAME_FALLBACK }
                .sortedWith(compareBy({ it.name }, { it.version }))
            return eligible.firstOrNull()?.createBuilder()?.enableHttp2(true)
                ?.enableQuic(selected == PlanRProductionProfile.HTTP3)?.build()
        }
        val built=runCatching{
            engine() ?: run {
                Tasks.await(CronetProviderInstaller.installProvider(value.applicationContext),20,TimeUnit.SECONDS)
                engine()
            }
        }.getOrNull()?:run{providerSlots.retired(lease);return false}
        val created=Provider(built,cronetCallbacks,trial,lease)
        // Optional provider metrics; no URLs, headers or identifiers retained.
        runCatching {
            built.addRequestFinishedListener(object:RequestFinishedInfo.Listener(created.callbacks){
                override fun onRequestFinished(info:RequestFinishedInfo){
                    runCatching { trial.recordCronetSocket(info.metrics.socketReused) }
                }
            })
        }
        // Compare before taking the provider lock: scope retirement takes
        // the transport monitor then the provider lock, never the reverse.
        synchronized(this) {
            val sameScope = scopedPools() === scoped
            synchronized(lock){
                if(sameScope && provider==null && trial != null && PlanRProduction.current===trial &&
                        trial.transportProfile.cronet){
                        provider=created;trial.comparison?.providerVersion=built.versionString;return true
                    }
            }
        }
        dispose(created)
        return synchronized(lock){provider?.trial===trial && provider!=null}
    }
    private fun dispose(value:Provider){
        // At most one shutdown worker and at most three admitted provider
        // owners. A failed shutdown retains its slot, never admits an
        // unbounded herd of retiring engines or misreports release.
        try {
            retirementExecutor.execute {
                runCatching{value.engine.shutdown()}.onSuccess {
                    providerSlots.retired(value.lease)
                }.onFailure {
                    android.util.Log.w("PitwallPlanR","CRONET_RETIRE_FAILED type=${it.javaClass.simpleName} owners=${providerSlots.activeOwners()}")
                }
            }
        }catch(error:Exception){
            android.util.Log.w("PitwallPlanR","CRONET_RETIRE_UNCONFIRMED type=${error.javaClass.simpleName}")
        }
    }
    @Synchronized fun retireNative(){NativePlanRMediaSource.retire()}
    @Synchronized fun prepareNative(profile:PlanRProductionProfile):Boolean{
        val trial=PlanRProduction.current
        if(profile.rustProtocol==0||trial?.transportProfile!=profile)return false
        val scoped = scopedPools()
        val ready=NativePlanRMediaSource.prepare(profile.rustProtocol)
        if(scopedPools() !== scoped || PlanRProduction.current!==trial){NativePlanRMediaSource.retire();return false}
        return ready
    }
    fun retireHttp3(){
        val disposeNow=synchronized(lock){
            val old=provider?:return
            provider=null;old.retiring=true
            old.takeIf{it.readers==0}
        }
        disposeNow?.let(::dispose)
    }
    private fun acquire(trial: PlanRProduction.Trial?):Provider?=synchronized(lock){
        provider?.takeIf { it.trial===trial }?.also{it.readers++}
    }
    private fun release(value:Provider){
        val disposeNow=synchronized(lock){
            check(value.readers>0);value.readers--;value.retiring&&value.readers==0
        }
        if(disposeNow)dispose(value)
    }

    /** Immutable factory identity, including direct diagnostic restarts.
     * A stopped asynchronous loader cannot inherit its replacement's trial. */
    class SourceSession {
        private val owner=PlanRProduction.current
        val epoch=owner?.comparison?.sourceEpoch ?: 0L
        fun trial()=PlanRProduction.mediaTrial(owner)?.takeIf{it.comparison?.acceptsSource(epoch)!=false}
    }
    fun factory(userAgent:String,headers:Map<String,String> = emptyMap(),session:SourceSession=SourceSession()):DataSource.Factory{
        val fixedHeaders = headers.toMap()
        val baseline=DefaultHttpDataSource.Factory().setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(false).setDefaultRequestProperties(fixedHeaders)
        return DataSource.Factory{Source(baseline,userAgent,fixedHeaders,session)}
    }
    internal class Source(private val baseline:DataSource.Factory,private val userAgent:String,
                         private val headers:Map<String,String>,private val session:SourceSession):DataSource,PlanRHttpStatus,
                         app.grandvisor.tiled.ArchiveRequestVariantEvidence {
        override fun boundArchiveVariants() = marker.boundArchiveSelectors
        private var lastResponseCode = -1
        override fun planRResponseCode():Int =
            ((source as? PlanRHttpStatus)?.planRResponseCode()
                ?: (source as? HttpDataSource)?.responseCode ?: -1)
                .takeIf { it > 0 } ?: lastResponseCode
        override fun planRProviderFailure(): NetworkRetryBudget.Failure? = marker.callFailure?.let {
            if (marker.callCancelled || PickerReadCancellation.cancelled()) NetworkRetryBudget.Failure.CANCELLED
            else NetworkRetryBudget.classify(it)
        }
        private val listeners=ArrayList<TransferListener>()
        private var source:DataSource?=null
        private var provider:Provider?=null
        private var trial:PlanRProduction.Trial?=null
        // Only matched client callbacks can measure request-to-response.
        // An open() return, another attempt or a fallback is not wire timing.
        internal fun headerWaitNs(requestId: Long): Long? {
            val m = marker
            val sent = m.requestHeadersNs
            val received = m.responseObservedNs
            if (requestId <= 0 || m.recoveryRequestId != requestId || m.fallback ||
                m.responseEvidence != "OKHTTP_CALLBACK" || sent <= 0 || received < sent) return null
            return received - sent
        }

        private var marker=Marker()

        // Used only by the framed CMAF reader after a complete verified body.
        // A transport request, cached response or 304 alone cannot attest it.
        internal fun completedDirectMediaRead(): Boolean =
            marker.provider == "OKHTTP" && marker.directNetworkBody && !failed && bytes > 0L &&
                (if (expected < 0L) eof else bytes == expected)

        private var started=0L
        private var first=-1L
        private var expected=-1L
        private var bytes=0L
        private var eof=false
        private var failed=false
        private var failureKind = "UNCLASSIFIED"
        private fun recordFailure(error: Exception) {
            if (failed) return
            failed = true
            failureKind = generateSequence(error as Throwable?) { it.cause }.take(8).mapNotNull {
                when (it) {
                    is java.net.SocketTimeoutException -> "SOCKET_TIMEOUT"
                    is java.io.InterruptedIOException, is InterruptedException -> "INTERRUPTED_IO"
                    is HttpDataSource.InvalidResponseCodeException -> "HTTP_${it.responseCode}"
                    is java.util.concurrent.CancellationException -> "CANCELLED_TASK"
                    else -> null
                }
            }.firstOrNull() ?: when(NetworkRetryBudget.classify(error)){
                NetworkRetryBudget.Failure.DNS->"DNS"
                NetworkRetryBudget.Failure.CONNECT->"CONNECT"
                NetworkRetryBudget.Failure.NATIVE_ADMISSION->"NATIVE_ADMISSION"
                NetworkRetryBudget.Failure.NATIVE_RUNTIME->"NATIVE_RUNTIME"
                NetworkRetryBudget.Failure.NATIVE_REJECTED->"NATIVE_REJECTED"
                NetworkRetryBudget.Failure.NATIVE_TRANSPORT_IO->"NATIVE_TRANSPORT_IO"
                NetworkRetryBudget.Failure.NATIVE_IO_UNKNOWN->"NATIVE_IO_UNKNOWN"
                else->"OTHER"
            }
        }
        private var responseRecorded=false
        override fun addTransferListener(listener:TransferListener){
            if(listener !in listeners){listeners.add(listener);source?.addTransferListener(listener)}
        }
        override fun open(dataSpec:DataSpec):Long{
            check(source==null)
            lastResponseCode = -1
            trial=session.trial()
            val comparison=trial?.comparison
            val role = MediaRequestRole.current()
            val receipt = MediaRequestRole.receipt()
            val request=comparison?.issueIfCurrent(session.epoch,SystemClock.elapsedRealtimeNanos(),dataSpec.uri.toString(), dataSpec.uri.lastPathSegment,
                dataSpec.httpMethodString, dataSpec.position, dataSpec.length, role, receipt)
            if(comparison!=null && request==null)trial=null
            marker=Marker(if(trial!=null)PlanSConnectionEvents() else null,request,MediaRequestRole.requestId(),role,receipt)
            val profile=trial?.transportProfile?:PlanRProductionProfile.STANDARD
            // Archive reuse keys already include URI/extent and the finite
            // owner's authorization, user agent and current network scope.
            // Custom/default header overrides are outside that contract.
            marker.attestArchiveSelectors = profile == PlanRProductionProfile.STANDARD &&
                dataSpec.uri.scheme == "https" &&
                dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET && dataSpec.httpBody == null &&
                dataSpec.httpRequestHeaders.isEmpty() &&
                headers.keys.all { it.equals("ascendontoken", true) || it.equals("entitlementtoken", true) }
            if (marker.attestArchiveSelectors)
                marker.expectedArchiveRange = androidx.media3.datasource.HttpUtil.buildRangeRequestHeader(
                    dataSpec.position, dataSpec.length)
            started=SystemClock.elapsedRealtime();first=-1;expected=-1;bytes=0;eof=false;failed=false;failureKind="UNCLASSIFIED";responseRecorded=false
            marker.requestedH3 = profile == PlanRProductionProfile.RUST_HTTP3 || profile == PlanRProductionProfile.HTTP3
            val eligible=dataSpec.uri.scheme=="https"&&dataSpec.httpBody==null&&
                (dataSpec.httpMethod==DataSpec.HTTP_METHOD_GET||dataSpec.httpMethod==DataSpec.HTTP_METHOD_HEAD)
            trial?.opened()
            // Use the observed ordinary HTTP pool for an eligible admission
            // fallback. Keep route fallback distinct from negotiated protocol.
            lateinit var pools: OrdinaryPools
            var mediaCall: MediaResponseCall? = null
            fun okHttpSource(client: OkHttpClient): DataSource {
                val requestMarker = marker
                val calls = Call.Factory { request ->
                    val admission = if (trial == null && comparison == null &&
                        profile == PlanRProductionProfile.STANDARD && role == PlanVRequestRole.MANDATORY &&
                        MediaRequestRole.prerequisiteOpen()) {
                        pools.prerequisites.acquire(request) {
                            it.request().tag(Marker::class.java)?.activeHttp2 == true
                        }
                    } else null
                    requestMarker.prerequisiteSlot = admission != null
                    val call = try {
                        MediaResponseCall((admission?.client ?: client).newCall(request.newBuilder()
                            .tag(Marker::class.java, requestMarker).build()), admission)
                    } catch (failure: Throwable) {
                        admission?.submitted?.invoke()
                        throw failure
                    }
                    mediaCall = call
                    PickerReadCancellation.attach(call)
                }
                return OkHttpDataSource.Factory(calls).setUserAgent(userAgent)
                    .setDefaultRequestProperties(headers).createDataSource()
            }
            fun observedOrdinary():DataSource {
                val requestMarker=marker
                requestMarker.provider="OKHTTP"
                requestMarker.sample?.let { it.provider="OKHTTP";it.actualProviderVersion=okhttp3.OkHttp.VERSION }
                val startNs = System.nanoTime()
                val client = pools.http2
                requestMarker.clientAcquireUs = (System.nanoTime() - startNs) / 1000L
                return okHttpSource(client)
            }
            try{
                pools=poolsFor(trial)
                val selected=if(eligible)when(profile){
                    PlanRProductionProfile.HTTP1,PlanRProductionProfile.HTTP2->{
                        marker.provider="OKHTTP"
                        request?.let { it.provider="OKHTTP";it.actualProviderVersion=okhttp3.OkHttp.VERSION }
                        val selectedClient=if(profile==PlanRProductionProfile.HTTP1)pools.http1 else pools.http2
                        okHttpSource(selectedClient)
                    }
                    PlanRProductionProfile.RUST_HTTP1,PlanRProductionProfile.RUST_HTTP2,PlanRProductionProfile.RUST_HTTP3->{
                        if(!NativePlanRMediaSource.eligible(dataSpec,profile.rustProtocol)){
                            marker.fallback=true;request?.fallback="INELIGIBLE_NATIVE";observedOrdinary()
                        }else{
                            val requestMarker=marker
                            val requestTrial=trial
                            requestMarker.provider="RUST_REQWEST"
                            request?.let { it.provider="RUST_REQWEST";it.actualProviderVersion="0.13.2" }
                            NativePlanRMediaSource(profile.rustProtocol,userAgent,headers,
                                onFailure={reason->requestTrial?.nativeTransportFailure(reason)},
                                nativeSpans=requestMarker.sample?.let{ sample ->
                                    NativeRequestSpans().also{ sample.nativeSpans=it }
                                },
                                onNativeOpenTiming={admission,headersWait->
                                    requestMarker.sample?.nativeAdmissionNs=admission
                                    requestMarker.sample?.nativeHeadersWaitNs=headersWait
                                }){actual->requestMarker.protocol=actual;requestMarker.responseHeadersSeen=true
                                    requestMarker.responseObservedNs=SystemClock.elapsedRealtimeNanos();requestMarker.responseEvidence="NATIVE_METADATA"
                                    requestMarker.sample?.headersNs=requestMarker.responseObservedNs}
                        }
                    }
                    PlanRProductionProfile.CRONET_HTTP2,PlanRProductionProfile.HTTP3->{
                        val owner=acquire(trial)
                        if(owner==null){marker.fallback=true;request?.fallback="CRONET_UNAVAILABLE";observedOrdinary()}else{
                            marker.provider="CRONET"
                            request?.let { it.provider="CRONET";it.actualProviderVersion=owner.engine.versionString }
                            provider=owner
                            val requestMarker=marker
                            CronetDataSource.Factory(PlanRCronetGuard(owner.engine){actual->requestMarker.protocol=actual.orEmpty();requestMarker.responseHeadersSeen=true;requestMarker.responseObservedNs=SystemClock.elapsedRealtimeNanos();requestMarker.responseEvidence="CRONET_CALLBACK";requestMarker.sample?.headersNs=requestMarker.responseObservedNs},owner.callbacks)
                                .setUserAgent(userAgent).setDefaultRequestProperties(headers)
                                .setConnectionTimeoutMs(8_000).setReadTimeoutMs(8_000).createDataSource()
                        }
                    }
                    else->{
                        // Standard media GET/HEAD uses the same persistent
                        // HTTP/2+HTTP/1.1 pool. Actual ALPN, never the requested
                        // profile name, is recorded by the interceptor.
                        observedOrdinary()
                    }
                }else{
                    if(profile.transportTrial || trial?.comparison!=null){marker.fallback=true;request?.fallback="INELIGIBLE_REQUEST"}
                    marker.provider="MEDIA3_DEFAULT"
                    baseline.createDataSource()
                }
                source=selected
                listeners.forEach(selected::addTransferListener)
                expected=try{selected.open(dataSpec)}catch(admission:NativeMediaAdmissionException){
                    // These two errors are returned before Rust sends a request.
                    // No fallback for TLS, HTTP authorization, redirects, range
                    // validation, partial transfer or cancellation failures.
                    check(selected is NativePlanRMediaSource && PlanRProduction.canUseNativeAdmissionFallback(admission.code))
                    request?.fallback="NATIVE_ADMISSION_${admission.code}"
                    trial?.nativeAdmissionFailure(admission.code)
                    selected.close()
                    source=null
                    // Optional work must not bypass the reserved native
                    // selected lanes by reopening on a second provider.
                    if(admission.code==-4L && MediaRequestRole.current()==PlanVRequestRole.SPECULATIVE){
                        request?.fallback=null
                        throw admission
                    }
                    marker.fallback=true
                    marker.protocol="unknown"
                    val ordinary=observedOrdinary()
                    source=ordinary
                    listeners.forEach(ordinary::addTransferListener)
                    ordinary.open(dataSpec)
                }
                // Successful HTTP open is response evidence even outside a
                // benchmark. Do not infer a send from provider invocation alone.
                marker.responseHeadersSeen = true
                if(marker.responseObservedNs==0L){marker.responseObservedNs=SystemClock.elapsedRealtimeNanos();marker.responseEvidence="OPEN_RETURN"}
                request?.let {
                    it.openEndNs=SystemClock.elapsedRealtimeNanos()
                    val actual=source
                    val responseHeaders=actual?.responseHeaders.orEmpty()
                    marker.responseHeadersSeen = true
                    // Only report advertisement presence, never host names or raw headers.
                    marker.h3Advertised=responseHeaders.entries.filter { header -> header.key.equals("Alt-Svc",true) }
                        .flatMap { header -> header.value }.any { value ->
                            Regex("""(?i)(?:^|,)\s*h3(?:-[0-9]+)?\s*=""").containsMatchIn(value)
                        }
                    it.serverAdvertisedH3=marker.h3Advertised
                    val validators=responseHeaders.entries.filter { header -> header.key.equals("ETag",true) }
                        .flatMap { header -> header.value }
                    trial?.comparison?.response(it,actual?.uri?.toString(),validators)
                }
                lastResponseCode = planRResponseCode()
                return expected
            }catch(error:Exception){
                recordFailure(error)
                val errorHeaders=source?.responseHeaders.orEmpty()
                marker.responseHeadersSeen = marker.responseHeadersSeen || errorHeaders.isNotEmpty() ||
                    error is HttpDataSource.InvalidResponseCodeException
                if(marker.responseHeadersSeen&&marker.responseObservedNs==0L){marker.responseObservedNs=SystemClock.elapsedRealtimeNanos();marker.responseEvidence="OPEN_ERROR_RESPONSE"}
                marker.h3Advertised=errorHeaders.entries.filter { header -> header.key.equals("Alt-Svc",true) }
                    .flatMap { header -> header.value }.any { value ->
                        Regex("""(?i)(?:^|,)\s*h3(?:-[0-9]+)?\s*=""").containsMatchIn(value)
                    }
                lastResponseCode = (error as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                    ?: planRResponseCode()
                throw error
            } finally {
                mediaCall?.endOpen()
            }
        }
        override fun read(buffer:ByteArray,offset:Int,length:Int):Int{
            try{
                val count=checkNotNull(source).read(buffer,offset,length)
                if(count>0){
                    if(first<0)first=SystemClock.elapsedRealtime()-started
                    marker.sample?.let { sample ->
                        val now=SystemClock.elapsedRealtimeNanos()
                        if(sample.firstReadNs==0L)sample.firstReadNs=now
                        sample.lastReadNs=now
                        trial?.comparison?.transferred?.addAndGet(count.toLong())
                        trial?.comparison?.bodyChunk(sample,buffer,offset,count)
                    }
                    bytes+=count
                }
                else if(count==C.RESULT_END_OF_INPUT) {
                    if (expected >= 0 && bytes < expected)
                        throw java.io.EOFException("Media response ended before its declared length")
                    eof=true
                }
                return count
            }catch(error:Exception){recordFailure(error);throw error}
        }
        override fun getUri():Uri?=source?.uri
        override fun getResponseHeaders():Map<String,List<String>> = source?.responseHeaders.orEmpty()
        override fun close(){
            val owner=source
            val observed=trial
            if(owner==null&&observed==null&&provider==null)return
            var retired = false
            try {
                owner?.close()
                retired = true
            } catch (error: Exception) {
                recordFailure(error)
                throw error
            } finally {
                // Finalize benchmark closure only after the actual provider
                // retires. A failed close remains outstanding until a later
                // verified close (or the bounded export marks it missing).
                // Dropping a failed
                // Cronet/OkHttp close would make the next call falsely report
                // retirement and release the enclosing origin recovery gate.
                marker.recoveryRequestId?.let { id ->
                    if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlayback",
                        "A2_PROVIDER_CLOSE id=$id provider=${marker.provider} confirmed=$retired")
                }
                if (retired) {
                    trial = null
                    source = null
                    val oldProvider = provider
                    provider = null
                    oldProvider?.let(::release)
                }
                // The provider can report a body read/retirement failure even
                // when the data source does not rethrow it to its caller.
                marker.callFailure?.let(::recordFailure)
                val duration=SystemClock.elapsedRealtime()-started
                val bodyComplete = eof || expected >= 0 && bytes == expected
                if (retired && !responseRecorded) {
                    responseRecorded = true
                    val cancellationObserved = marker.callCancelled ||
                        marker.role == PlanVRequestRole.SPECULATIVE && PickerReadCancellation.cancelled()
                    // A body fully delivered before cancellation remains
                    // complete. A concrete provider error remains a failure.
                    val cancelled = cancellationObserved && if (failed) {
                        failureKind == "OTHER" || OptionalGroupReceipt.cancellationOutcome(failureKind)
                    } else !bodyComplete
                    val requestFailed = failed || cancelled
                    val complete = !requestFailed && bodyComplete
                    val reason = if (cancelled) "CANCELLED_CALL" else failureKind
                    marker.sample?.let { request ->
                        observed?.comparison?.finish(request,marker.protocol,bytes,lastResponseCode,
                            if(requestFailed)reason else if(complete)"COMPLETE" else "PARTIAL",expected,SystemClock.elapsedRealtimeNanos())
                    }
                    observed?.record(marker.protocol,bytes,duration,first,complete,requestFailed,marker.fallback,reason,
                        marker.role,marker.optionalReceipt)
                    if(marker.connectionEventsObserved)marker.connections?.snapshot()?.let { observed?.recordConnectionEvents(it) }
                    marker.recoveryRequestId?.let { id ->
                        if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlayback",
                            "A2_PROVIDER_REQUEST id=$id provider=${marker.provider} protocol=${PlanVTransportSchedule.actual(marker.protocol.lowercase())} wire=${when { marker.responseHeadersSeen -> "RESPONSE_OBSERVED"; marker.requestHeadersSent -> "REQUEST_HEADERS_SENT"; failureKind=="NATIVE_ADMISSION"&&!marker.fallback -> "NOT_OPENED"; else -> "UNKNOWN" }} requestHeadersSent=${if(marker.okHttpEventsObserved)marker.requestHeadersSent else "UNKNOWN"} responseHeaders=${marker.responseHeadersSeen} requestHeadersElapsedNs=${marker.requestHeadersNs} responseObservedElapsedNs=${marker.responseObservedNs} responseEvidence=${marker.responseEvidence} callFailed=${if(marker.okHttpEventsObserved)marker.callFailed else "UNKNOWN"} cancelled=${marker.callCancelled} prerequisiteSlot=${marker.prerequisiteSlot}" +
                                " clientAcquireUs=${marker.clientAcquireUs} dnsUs=${durationUs(marker.dnsStartNs,marker.dnsEndNs)}" +
                                " connectIncludingTlsUs=${durationUs(marker.connectStartNs,marker.connectEndNs)}" +
                                " tlsUs=${durationUs(marker.tlsStartNs,marker.tlsEndNs)}")
                    }
                    if (DiagnosticLogs.recording && (requestFailed || bytes > 0L)) {
                        val sequence=diagnosticSequence.incrementAndGet()
                        if (requestFailed || sequence <= 16L || sequence % 16L == 0L) {
                            val outcome=TransportProtocolDiagnostics.classify(marker.protocol,marker.h3Advertised,
                                marker.responseHeadersSeen,marker.requestedH3,if(requestFailed)reason else null)
                            android.util.Log.i("PitwallPlanS", "S_NETWORK_RESPONSE protocol=${marker.protocol} " +
                                "h3Outcome=$outcome h3Advertised=${marker.h3Advertised} responseHeadersSeen=${marker.responseHeadersSeen} " +
                                "bytes=$bytes elapsedMs=$duration firstByteMs=$first complete=$complete failed=$requestFailed failureKind=${if(requestFailed) reason else "NONE"} fallbackRoute=${marker.fallback} " +
                                "roleAtOpen=${marker.role} sample=ONE_IN_SIXTEEN_AFTER_INITIAL")
                        }
                    }
                }
            }
        }
    }
}
