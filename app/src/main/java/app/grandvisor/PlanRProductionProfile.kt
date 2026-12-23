package app.grandvisor

import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import org.json.JSONArray

/** Session-only, explicit diagnostic alternatives. Normal playback always
 * uses STANDARD on restart. No option weakens authorization, DRM or quality. */
internal enum class PlanRProductionProfile(val title:String,val description:String) {
    STANDARD("Standard / current","Existing media transport and optimized Rust pipeline"),
    HTTP1("HTTP/1.1","OkHttp, HTTP/1.1 only"),
    HTTP2("HTTP/2","OkHttp, TLS negotiation; HTTP/1.1 fallback is not HTTP/2 evidence"),
    CRONET_HTTP2("Cronet HTTP/2","Native Cronet with QUIC disabled; only negotiated h2 counts"),
    HTTP3("Cronet HTTP/3","Cronet QUIC; only negotiated h3 counts"),
    RUST_HTTP1("Rust HTTP/1.1","Native reqwest / Tokio, Android system trust roots"),
    RUST_HTTP2("Rust HTTP/2","Native reqwest / Tokio, negotiated HTTP/2"),
    RUST_HTTP3("Rust HTTP/3","Native reqwest / Tokio QUIC, negotiated HTTP/3"),
    DIRECT_SOURCE_PRELOAD("Direct source preload","Opt-in picker replacement: Media3 source preparation only; same staged player/allocator, no extra decoder or archive prefetch"),
    NO_PREFETCH("No speculative prefetch","Compare against bounded startup and subsequent-group prefetch"),
    NO_REUSE("No optional source reuse","Disable cross-session clear replay fragment and metadata reuse"),
    SOURCE_ORDER("Source-order scheduling","Compare measured slow-source-first submission with source order"),
    FULL_RUST_PROOF("Full native Rust verification","Independent clear CMAF validation of native output; JVM reference composition is not used in production"),
    PROGRESSIVE_NATIVE("Progressive Rust worker","Use real clear network prefixes and verified protected slice candidates when geometry and memory permit; validate every published result"),
    RANGE_2("Two parallel HTTP ranges","Discovery probe plus two simultaneous strong-ETag clear CMAF ranges"),
    RANGE_4("Four parallel HTTP ranges","Discovery probe plus four simultaneous strong-ETag clear CMAF ranges"),
    NO_EARLY_INSPECTION("No early CMAF inspection","Compare download-time framing and feed-local proof overlap");

    val rustProtocol:Int get()=when(this){RUST_HTTP1->1;RUST_HTTP2->2;RUST_HTTP3->3;else->0}
    val cronet:Boolean get()=this==CRONET_HTTP2||this==HTTP3
    val transportTrial:Boolean get()=this==HTTP1||this==HTTP2||cronet||rustProtocol>0
    /** Rolling/protected prefix work is supported; finite-clear-only trials
     * must not claim a result on a different backend. */
    val requiresFiniteClear:Boolean get()=this in setOf(NO_PREFETCH,NO_REUSE,SOURCE_ORDER,FULL_RUST_PROOF,RANGE_2,RANGE_4)
}

internal object PlanRProduction {
    private val sequence=AtomicLong()
    @Volatile var current: Trial?=null
        private set
    val mode get()=current?.profile?:PlanRProductionProfile.STANDARD
    fun select(profile: PlanRProductionProfile, productionPicker: Boolean = false): Trial =
        Trial(sequence.incrementAndGet(), profile, productionPicker = productionPicker).also { current = it }
    fun compare(pipeline: PlanRProductionProfile, attempt: PlanVTransportAttempt): Trial {
        require(pipeline == PlanRProductionProfile.STANDARD || pipeline == PlanRProductionProfile.PROGRESSIVE_NATIVE)
        return Trial(sequence.incrementAndGet(), pipeline, attempt).also { current = it }
    }
    fun reset(){current=null}
    /** Experimental networking must be explicitly owned by this media source.
     * Non-transport trials only observe the normal network path. */
    fun mediaTrial(owner:Trial?,selected:Trial?=current):Trial? =
        selected?.takeIf{it.comparison==null && !it.profile.transportTrial || it===owner}
    fun canUseNativeAdmissionFallback(code:Long):Boolean = code == -4L || code == -7L
    val prefetch get()=mode!=PlanRProductionProfile.NO_PREFETCH
    val reuse get()=mode!=PlanRProductionProfile.NO_REUSE
    val earlyInspection get()=mode!=PlanRProductionProfile.NO_EARLY_INSPECTION

    fun allowsPreparedPicker(trial: Trial?): Boolean =
        current === trial && (trial == null || trial.productionPicker &&
            trial.profile == PlanRProductionProfile.STANDARD && trial.comparison == null)

    internal class Trial(val id:Long,val profile:PlanRProductionProfile,val comparison:PlanVTransportAttempt?=null,
                         val productionPicker: Boolean = false) {
        val transportProfile get() = comparison?.arm?.profile ?: profile
        @Volatile var terminalStartupFailure:String?=null
            private set
        fun failTransportPreparation(){
            if(comparison!=null && terminalStartupFailure==null)terminalStartupFailure="Transport candidate preparation failed"
        }
        fun failStrictHttp3Startup(reason:String):Boolean{
            if(transportProfile!=PlanRProductionProfile.RUST_HTTP3||
                reason !in setOf("Native media transport unavailable","Native media timeout"))return false
            terminalStartupFailure=reason
            return true
        }
        private var opened=0L
        private var closed=0L
        private var complete=0L
        private var failed=0L
        private val requestFailureKinds = mutableMapOf<String, Long>()
        private class RequestCounts(var requests: Long = 0, var bodyBytes: Long = 0) {
            fun record(read: Long) { requests++; bodyBytes += read }
            fun json() = JSONObject().put("requests", requests).put("bodyBytes", bodyBytes)
        }
        private class RoleTraffic {
            val complete = RequestCounts()
            val partial = RequestCounts()
            val failed = RequestCounts()
            val cancellationsOrInterrupts = RequestCounts()
        }
        private val requestTraffic = Array(PlanVRequestRole.entries.size) { RoleTraffic() }
        private val retiredOptionalCandidates = mutableMapOf<OptionalGroupReceipt, RequestCounts>()
        private val omittedOptionalRetirements = RequestCounts()
        private var partial=0L
        private var bytes=0L
        private var matchedBytes=0L
        private var matched=0L
        private var fallback=0L
        private val nativeAdmissionFailures=linkedMapOf<String,Long>()
        @Synchronized fun nativeAdmissionFailure(code:Long){
            val reason=when(code){-4L->"SESSION_CAPACITY";-7L->"CLIENT_MISSING_OR_PROTOCOL_MISMATCH";else->"OTHER"}
            nativeAdmissionFailures[reason]=(nativeAdmissionFailures[reason]?:0L)+1L
        }
        private var nativeProofs=0L
        private var nativeIndependentProofs=0L
        private var nativeIndependentProgressiveProofs=0L
        private var nativePrefixComparedProofs=0L
        private var progressiveProofs=0L
        private var networkProgressiveProofs=0L
        private var prefixUnitAttempts=0
        private var prefixUnitProofs=0L
        private var prefixUnitBytes=0L
        private var progressiveInitTransferredBytes=0L
        @Synchronized fun progressiveInitTransferred(bytes:Long){
            if(bytes>0L)progressiveInitTransferredBytes+=bytes
        }
        @Synchronized fun claimPrefixUnitProbe():Boolean {
            if (profile!=PlanRProductionProfile.PROGRESSIVE_NATIVE || prefixUnitAttempts>=3 || prefixUnitProofs>0) return false
            prefixUnitAttempts++
            return true
        }
        @Synchronized fun recordPrefixUnitProbe(bytes:Int) {
            if (bytes>0) { prefixUnitProofs++; prefixUnitBytes+=bytes.toLong() }
        }
        private var networkEarlyPictures=0L
        private var networkOverlapMs=0L
        private var protectedProgressiveFragments=0L
        private var protectedProgressiveSlices=0L
        private var protectedProgressivePictures=0L
        private var protectedColdProgressiveFragments=0L
        private var protectedColdProgressiveSlices=0L
        private var protectedColdProgressivePictures=0L
        private var nativeFallbacks=0L
        private val nativeFallbackReasons=linkedMapOf<String,Long>()
        private var rangeProofs=0L
        private var rangeDeclined=0L
        private var rangeProofDeclines=0
        private val rangeDeclineReasons=linkedMapOf<String,Long>()
        private val progressiveDeclineReasons=linkedMapOf<String,Long>()
        private val nativeTransportFailures=linkedMapOf<String,Long>()
        @Synchronized fun nativeTransportFailure(reason:String){
            val key=reason.take(100)
            if(key in nativeTransportFailures||nativeTransportFailures.size<16)
                nativeTransportFailures[key]=(nativeTransportFailures[key]?:0L)+1L
        }
        @Synchronized fun progressiveDeclined(reason:String){
            val key=reason.take(100)
            if(key in progressiveDeclineReasons||progressiveDeclineReasons.size<24)
                progressiveDeclineReasons[key]=(progressiveDeclineReasons[key]?:0L)+1L
        }
        @Synchronized fun rangeProbeAllowed():Boolean=rangeProofDeclines<2
        @Synchronized fun rangeDeclined(reason:String,proofFailure:Boolean=false){
            rangeDeclined++
            if(proofFailure)rangeProofDeclines++
            val key=reason.take(100)
            if(key in rangeDeclineReasons||rangeDeclineReasons.size<24)
                rangeDeclineReasons[key]=(rangeDeclineReasons[key]?:0L)+1L
        }
        private var fetchGroups=0L
        private var sourceCacheHits=0L
        private var rollingGroups=0L
        private var rollingEarlyInspectedFeeds=0L
        private val protocols=linkedMapOf<String,Long>()
        private var cronetSocketSamples=0L
        private var cronetReusedSockets=0L
        @Synchronized fun recordCronetSocket(reused:Boolean){cronetSocketSamples++;if(reused)cronetReusedSockets++}
        private var connectionCallsObserved=0L
        private var dnsStarts=0L
        private var connectStarts=0L
        private var connectCompleted=0L
        private var tlsHandshakes=0L
        private var connectionFresh=0L
        private var connectionReuse=0L
        @Synchronized fun recordConnectionEvents(events:PlanSConnectionEvents.Snapshot){
            connectionCallsObserved++
            dnsStarts+=events.dnsStarted;connectStarts+=events.connectsStarted
            connectCompleted+=events.connectsCompleted;tlsHandshakes+=events.tlsHandshakes
            connectionFresh+=events.acquiredAfterConnect;connectionReuse+=events.acquiredWithoutConnect
        }
        private val times=ArrayList<Long>()
        private val firstBytes=ArrayList<Long>()
        private var eligibleTransferSamples=0L
        private var peakInFlight=0L
        @Synchronized fun opened(){opened++;peakInFlight=maxOf(peakInFlight,opened-closed)}
        @Synchronized fun record(protocol:String,read:Long,wall:Long,first:Long,done:Boolean,error:Boolean,
                                 fallbackRoute:Boolean=false,failureKind:String="UNCLASSIFIED",
                                 role:PlanVRequestRole=PlanVRequestRole.UNCLASSIFIED,
                                 optionalReceipt:OptionalGroupReceipt?=null){
            closed++;bytes+=read
            if(error) requestFailureKinds[failureKind] = requestFailureKinds.getOrDefault(failureKind,0L) + 1L
            if(error)failed++ else if(done)complete++ else partial++
            val traffic = requestTraffic[role.ordinal]
            when {
                error -> traffic.failed
                done -> traffic.complete
                else -> traffic.partial
            }.record(read)
            if (error && OptionalGroupReceipt.cancellationOutcome(failureKind)) {
                traffic.cancellationsOrInterrupts.record(read)
                // Retirement must precede provider close. A late seal may
                // establish that the original owner had no foreground joiner.
                if (role == PlanVRequestRole.SPECULATIVE && !fallbackRoute && optionalReceipt?.isRetired() == true) {
                    val counts = retiredOptionalCandidates[optionalReceipt] ?: if (retiredOptionalCandidates.size < 256) {
                        RequestCounts().also { retiredOptionalCandidates[optionalReceipt] = it }
                    } else omittedOptionalRetirements
                    counts.record(read)
                }
            }
            val actual=when{
                protocol=="http/1.1"||protocol=="http/1.0"->protocol
                protocol=="h2"->"h2"
                protocol.startsWith("h3")||protocol.startsWith("quic")&&protocol.contains("h3")->"h3"
                protocol=="fallback"->"fallback"
                else->"unknown"
            }
            protocols[actual]=(protocols[actual]?:0L)+1
            val expected=comparison?.arm?.protocol ?: when(transportProfile){
                PlanRProductionProfile.HTTP1,PlanRProductionProfile.RUST_HTTP1->"http/1.1"
                PlanRProductionProfile.HTTP2,PlanRProductionProfile.CRONET_HTTP2,PlanRProductionProfile.RUST_HTTP2->"h2"
                PlanRProductionProfile.HTTP3,PlanRProductionProfile.RUST_HTTP3->"h3"
                else->null
            }
            // Negotiating the same protocol after leaving a requested Rust
            // provider does not qualify that provider's experiment.
            val usedFallback = fallbackRoute || actual=="fallback"
            if(expected!=null&&(usedFallback||actual!=expected))fallback++
            if(expected!=null&&!usedFallback&&actual==expected&&done&&!error&&read>0){matched++;matchedBytes+=read}
            if(done&&!error&&read>0){
                eligibleTransferSamples++
                if(times.size<4096){times.add(wall);if(first>=0)firstBytes.add(first)}
            }
        }
        @Synchronized fun nativeProof(progressive:Boolean,earlyPictures:Int=0,overlapMs:Long=0L){
            nativeProofs++
            if(progressive)progressiveProofs++
            if(progressive&&earlyPictures>0&&overlapMs>0L){
                networkProgressiveProofs++;networkEarlyPictures+=earlyPictures;networkOverlapMs+=overlapMs
            }
        }
        @Synchronized fun nativeIndependentProof(progressive:Boolean,earlyPictures:Int,overlapMs:Long){
            nativeIndependentProofs++
            if(progressive)nativeIndependentProgressiveProofs++
            if(progressive&&earlyPictures>0&&overlapMs>0L){
                nativePrefixComparedProofs++
                networkEarlyPictures+=earlyPictures
                networkOverlapMs+=overlapMs
            }
        }
        @Synchronized fun protectedProgressive(slices:Int,pictures:Int=0){
            if(slices>0&&pictures>=0){
                protectedProgressiveFragments++
                protectedProgressiveSlices+=slices
                protectedProgressivePictures+=pictures
            }
        }
        @Synchronized fun protectedColdProgressive(slices:Int,pictures:Int=0){
            if(slices>0&&pictures>=0){
                protectedColdProgressiveFragments++
                protectedColdProgressiveSlices+=slices
                protectedColdProgressivePictures+=pictures
            }
        }
        @Synchronized fun nativeFallback(reason:String="UNCLASSIFIED"){
            nativeFallbacks++
            val key=reason.take(100)
            if(key in nativeFallbackReasons||nativeFallbackReasons.size<32)
                nativeFallbackReasons[key]=(nativeFallbackReasons[key]?:0L)+1L
        }
        @Synchronized fun ranges(success:Boolean){if(success)rangeProofs++ else rangeDeclined++}
        @Synchronized fun group(hits:Int){fetchGroups++;sourceCacheHits+=hits}
        @Synchronized fun rollingGroup(earlyInspected:Int){
            rollingGroups++
            rollingEarlyInspectedFeeds+=earlyInspected.coerceAtLeast(0)
        }
        // Called with the trial lock. Candidate receipts carry only group
        // state, and are re-evaluated at export after late joins have resolved.
        private fun requestTrafficSnapshot(): JSONObject {
            val byRole = JSONObject()
            for (role in PlanVRequestRole.entries) {
                val counts = requestTraffic[role.ordinal]
                byRole.put(role.name, JSONObject()
                    .put("complete", counts.complete.json())
                    .put("partial", counts.partial.json())
                    .put("failed", counts.failed.json())
                    .put("cancellationsOrInterrupts", counts.cancellationsOrInterrupts.json()))
            }
            val retired = RequestCounts()
            for ((receipt, counts) in retiredOptionalCandidates) {
                if (receipt.retiredWithoutPromotion()) {
                    retired.requests += counts.requests
                    retired.bodyBytes += counts.bodyBytes
                }
            }
            return JSONObject().put("scope", "CLIENT_BODY_READS_AT_PROVIDER_CLOSE")
                .put("byRoleAtOpen", byRole)
                .put("verifiedRetiredOptional", retired.json())
                .put("omittedOptionalRetirementCandidates", omittedOptionalRetirements.json())
        }
        private fun percentile(sorted:List<Long>,p:Double):Long{
            if(sorted.isEmpty())return -1
            return sorted[(kotlin.math.ceil(sorted.size*p).toInt()-1).coerceIn(0,sorted.lastIndex)]
        }
        @Synchronized fun snapshot(includeRawSamples:Boolean = true):JSONObject {
            val nativeMetrics=if(transportProfile.rustProtocol>0) runCatching { NativePlanRHttp.metrics(transportProfile.rustProtocol) }.getOrNull()?.takeIf{it.size==11} else null
            val sortedTimes=times.sorted()
            val sortedFirst=firstBytes.sorted()
            return JSONObject()
            .put("trial",id).put("profile",profile.name).put("opened",opened).put("closed",closed)
            .put("terminalStartupFailure",terminalStartupFailure?:JSONObject.NULL)
            .put("inFlight",(opened-closed).coerceAtLeast(0)).put("peakConcurrentRequests",peakInFlight).put("complete",complete)
            .put("requestedTransportProvider",when { transportProfile.rustProtocol>0 -> "REQWEST_0.13.2_TOKIO_RUSTLS"; transportProfile.cronet -> "CRONET"; else -> "OKHTTP" })
            .put("partial",partial).put("failed",failed).put("bytes",bytes)
            .put("requestFailureKinds",JSONObject(requestFailureKinds as Map<*,*>))
            .put("requestTraffic",requestTrafficSnapshot())
            .put("protocolMatchedRequests",matched).put("protocolMatchedBytes",matchedBytes)
            .put("protocolFallbackOrUnknown",fallback).put("actualProtocols",JSONObject(protocols as Map<*,*>))
            .put("okHttpConnectionEvents",JSONObject().put("callsObserved",connectionCallsObserved)
                .put("dnsStarted",dnsStarts).put("connectsStarted",connectStarts).put("connectsCompleted",connectCompleted)
                .put("tlsHandshakesCompleted",tlsHandshakes).put("acquiredAfterConnect",connectionFresh)
                .put("acquiredWithoutConnect",connectionReuse)
                .put("scope","OKHTTP_CALL_EVENTS_ONLY_NATIVE_AND_QUIC_UNMEASURED"))
            .put("cronetSocketEvents",JSONObject().put("finishedRequestSamples",cronetSocketSamples).put("socketReused",cronetReusedSockets).put("scope","ASYNCHRONOUS_CRONET_FINISHED_REQUEST_METRICS"))
            .put("nativeTransportMetrics",nativeMetrics?.let { JSONObject().put("clientAdmissions",it[0]).put("peakRegistrySessions",it[1])
                .put("maxAcceptedResponseChunkBytes",it[2]).put("deliveredBytes",it[3]).put("sessionLimit",it[4]).put("responseChunkLimitBytes",it[5])
                .put("scope","NATIVE_CLIENT_LIFETIME_REGISTRY_AND_APPLICATION_CHUNKS_NOT_SOCKET_BUFFERS")
                .put("acceptedChunkBytes",it[7]).put("discardedUnreadBytes",it[8])
                .put("retiredResponseBodies",it[9]).put("registrySlotsInUse",it[10])
                // Registry mutations and the snapshot share a lock. Chunk counters
                // can advance independently while any slot is still in use.
                .put("acceptedBytesReconciled",if(it[10]==0L) it[7]==it[3]+it[8] else JSONObject.NULL)
                .put("tcpConnectorAttempts",if(it[6]>=0)it[6] else JSONObject.NULL)
                .put("connectionReuse",if(it[6]>=0)"TCP_CONNECTOR_ATTEMPTS_NOT_SOCKET_IDENTITY" else "QUIC_POOL_ENABLED_ACTUAL_REUSE_UNMEASURED") } ?: JSONObject.NULL)
            .put("nativeAdmissionFailures",JSONObject(nativeAdmissionFailures as Map<*,*>))
            .put("nativeExactProofs",nativeProofs).put("progressiveExactProofs",progressiveProofs)
            .put("nativeIndependentProofs",nativeIndependentProofs)
            .put("nativeIndependentProgressiveProofs",nativeIndependentProgressiveProofs)
            .put("nativePrefixComparedProofs",nativePrefixComparedProofs)
            .put("networkProgressiveProofs",networkProgressiveProofs)
            .put("networkEarlyPictures",networkEarlyPictures).put("networkOverlapMs",networkOverlapMs)
            .put("prefixIndependentUnitAttempts",prefixUnitAttempts)
            .put("prefixIndependentUnitProofs",prefixUnitProofs).put("prefixIndependentUnitBytes",prefixUnitBytes)
            .put("progressiveInitTransferredBytes",progressiveInitTransferredBytes)
            .put("protectedProgressiveFragments",protectedProgressiveFragments)
            .put("protectedProgressiveSlices",protectedProgressiveSlices)
            .put("protectedProgressivePictures",protectedProgressivePictures)
            .put("protectedColdProgressiveFragments",protectedColdProgressiveFragments)
            .put("protectedColdProgressiveSlices",protectedColdProgressiveSlices)
            .put("protectedColdProgressivePictures",protectedColdProgressivePictures)
            .put("nativeFallbacks",nativeFallbacks).put("nativeFallbackReasons",JSONObject(nativeFallbackReasons as Map<*,*>))
            .put("rangeAssemblies",rangeProofs).put("rangeDeclined",rangeDeclined)
            .put("rangeProofDeclines",rangeProofDeclines)
            .put("rangeDeclineReasons",JSONObject(rangeDeclineReasons as Map<*,*>))
            .put("progressiveDeclineReasons",JSONObject(progressiveDeclineReasons as Map<*,*>))
            .put("nativeTransportFailures",JSONObject(nativeTransportFailures as Map<*,*>))
            .put("fetchGroups",fetchGroups).put("sourceCacheHits",sourceCacheHits)
            .put("rollingGroups",rollingGroups).put("rollingEarlyInspectedFeeds",rollingEarlyInspectedFeeds)
            .put("eligibleTransferSampleCount",eligibleTransferSamples)
            .put("transferSamplePolicy","FIRST_4096_SUCCESSFUL_NONEMPTY_COMPLETIONS")
            .put("transferSamplesOmitted",eligibleTransferSamples-times.size)
            .put("transferSampleCount",times.size).put("transferP50Ms",percentile(sortedTimes,.50))
            .put("transferP95Ms",percentile(sortedTimes,.95)).put("transferP99Ms",percentile(sortedTimes,.99))
            .put("p99Qualified",times.size>=100).put("firstByteP50Ms",percentile(sortedFirst,.50))
            .also { snapshot ->
                if (includeRawSamples) snapshot.put("rawTransferMs",JSONArray(times)).put("rawFirstByteMs",JSONArray(firstBytes))
                else snapshot.put("rawSampleScope","CAMPAIGN_TOTALS_ONLY")
            }
        }
    }
}
