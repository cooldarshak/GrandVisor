package app.grandvisor

import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Independent from the scene pipeline. The standard arm discloses the negotiated version. */
internal enum class PlanVTransportArm(val profile: PlanRProductionProfile, val protocol: String?) {
    STANDARD(PlanRProductionProfile.STANDARD, null),
    OKHTTP_H1(PlanRProductionProfile.HTTP1, "http/1.1"),
    OKHTTP_H2(PlanRProductionProfile.HTTP2, "h2"),
    CRONET_H2(PlanRProductionProfile.CRONET_HTTP2, "h2"),
    CRONET_H3(PlanRProductionProfile.HTTP3, "h3"),
    RUST_H1(PlanRProductionProfile.RUST_HTTP1, "http/1.1"),
    RUST_H2(PlanRProductionProfile.RUST_HTTP2, "h2"),
    RUST_H3(PlanRProductionProfile.RUST_HTTP3, "h3");

    fun accepts(actual: String): Boolean = if (protocol == null)
        actual == "h2" || actual == "http/1.1" else actual == protocol
}

internal object PlanVTransportSchedule {
    /** Randomized labels and starting rotation, Williams ordering including reversed rows for odd n. */
    fun block(seed: Long, arms: List<PlanVTransportArm>, block: Int): List<PlanVTransportArm> {
        require(arms.isNotEmpty() && arms.distinct() == arms && block >= 0)
        val labels = arms.toMutableList()
        val rng = Random(seed)
        java.util.Collections.shuffle(labels, rng)
        val n = labels.size
        val rotation = (rng.nextInt(n) + block) % n
        val result = List(n) { i ->
            val shift = if (i % 2 == 0) -(i / 2) else (i + 1) / 2
            labels[Math.floorMod(rotation + shift, n)]
        }
        return if (n % 2 != 0 && block / n % 2 == 1) result.asReversed() else result
    }
    private val http3Protocol = Regex("""(?:h3(?:-[0-9]+)?|quic/(?:1\+)?h3(?:-[0-9]+)?)""")
    fun actual(value: String): String = when {
        value == "h2" || value == "http/1.1" || value == "http/1.0" -> value
        http3Protocol.matches(value) -> "h3"
        else -> "unknown"
    }
    fun digest(value: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value)
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (byte in digest) {
                append(hex[(byte.toInt() and 255) ushr 4])
                append(hex[byte.toInt() and 15])
            }
        }
    }
}

/** Issuing intent only; SPECULATIVE is not proof that an owner was retired. */
internal enum class PlanVRequestRole { MANDATORY, SPECULATIVE, UNCLASSIFIED }

/** Per request. The open result and body retirement write disjoint portions.
 * No handle, origin, headers or raw bytes are exported. Unentered phases stay null.
 * Durations cannot be compared as absolute timestamps against Android clocks. */
internal class NativeRequestSpans {
    val words=LongArray(10){-1L}
    var openError:Long?=null
    var readError:Int?=null
    fun writeTo(row:JSONObject){
        fun measured(index:Int):Any=words[index].takeIf{it>=0L} ?: JSONObject.NULL
        row.put("nativeAdmissionNs",measured(0))
            .put("nativeRequestPreparationNs",measured(1))
            .put("nativeSendToHeadersNs",measured(2))
            .put("nativeSendToFailureNs",measured(3))
            .put("nativeHeaderValidationNs",measured(4))
            .put("nativeHttpStatus",measured(5))
            .put("nativeBodyWaitNs",measured(6))
            .put("nativeFirstChunkWaitNs",measured(7))
            .put("nativeChunkRequests",measured(8))
            .put("nativeLastFailedChunkWaitNs",measured(9))
            .put("nativeOpenError",openError ?: JSONObject.NULL)
            .put("nativeReadError",readError ?: JSONObject.NULL)
    }
}

/** Only lives during the explicit comparison. Close and headers always belong to the issuing phase. */
internal class PlanVTransportAttempt(
    val block: Int, val arm: PlanVTransportArm, val attempt: Int, val seed: Long,
    private val resourceSalt: String, val transferred: AtomicLong, val bodyIdentityEnabled:Boolean=false
) {
    enum class Phase { SETUP, COLD_START, WARM_START, STEADY, DRAIN }
    @Volatile var phase = Phase.SETUP
    @Volatile var sourceEpoch=0L
        private set
    private var sealed=false
    @Synchronized fun startWarmSource(){sourceEpoch++;phase=Phase.WARM_START}
    @Synchronized fun seal(){sealed=true;phase=Phase.DRAIN}
    @Synchronized fun acceptsSource(epoch:Long)=!sealed && epoch==sourceEpoch
    @Synchronized fun phaseForSource(epoch:Long)=phase.takeIf{acceptsSource(epoch)}
    @Synchronized fun issueIfCurrent(epoch:Long,now:Long,uri:String,filename:String?,method:String,position:Long,length:Long,
                                     role:PlanVRequestRole=PlanVRequestRole.UNCLASSIFIED, receipt:OptionalGroupReceipt?=null):Request? =
        if(acceptsSource(epoch))issue(now,uri,filename,method,position,length,role,receipt) else null
    @Volatile var providerVersion: String? = null
    data class Request(
        val sequence: Long, val phase: Phase, val issuedNs: Long, val resource: String, val kind: String,
        val position: Long, val length: Long, val method: String, val worker: String, val role:PlanVRequestRole,
        internal val optionalReceipt:OptionalGroupReceipt?
    ) {
        @Volatile var dnsStartNs = 0L
        @Volatile var dnsEndNs = 0L
        @Volatile var connectStartNs = 0L
        @Volatile var connectEndNs = 0L
        @Volatile var tlsStartNs = 0L
        @Volatile var tlsEndNs = 0L
        @Volatile var acquiredConnectionWithoutConnect: Boolean? = null
        var nativeSpans:NativeRequestSpans?=null
        var nativeAdmissionNs: Long? = null
        var nativeHeadersWaitNs: Long? = null
        @Volatile var headersNs = 0L
        @Volatile var openEndNs = 0L
        var firstReadNs = 0L
        var lastReadNs = 0L
        var provider = "PLATFORM"
        var actualProviderVersion: String? = null
        var fallback: String? = null
        var responseEntity: String? = null
        internal var bodyDigest: MessageDigest? = null
        internal var bodyDigestBytes = 0L
        internal var bodyDigestTimeNs = 0L
        @Volatile var serverAdvertisedH3: Boolean? = null
    }
    private data class Finished(val request: Request, val protocol: String, val bytes: Long,
        val status: Int, val outcome: String, val expectedLength: Long, val closeNs: Long,
        val ownerRetiredAtClose:Boolean)
    private val bodyBudgetUsed=AtomicLong()
    private val completed = mutableListOf<Finished>()
    private val groupEvidence = mutableListOf<JSONObject>()
    @Synchronized fun group(at: Phase, segment: Int, workers: Int, order: List<Int>, hits: Int, foreground: Boolean,
                            queue: LongArray, reads: LongArray, elapsedNs: Long) {
        if (groupEvidence.size >= MAX_REQUESTS) { overflow=true; return }
        groupEvidence += JSONObject().put("phase",at.name).put("segment",segment).put("workers",workers)
            .put("submissionOrder",JSONArray(order)).put("sourceHits",hits).put("foreground",foreground)
            .put("queueMs",JSONArray(queue.toList())).put("readMs",JSONArray(reads.toList())).put("groupNs",elapsedNs)
    }
    @Synchronized fun unfinished() = issued.sum() - closed.sum()
    private val issued = LongArray(Phase.entries.size)
    private val closed = LongArray(Phase.entries.size)
    private val issuedRoles=Array(Phase.entries.size){LongArray(PlanVRequestRole.entries.size)}
    private val closedRoles=Array(Phase.entries.size){LongArray(PlanVRequestRole.entries.size)}
    private var overflow = false
    private var sequence = 0L
    @Synchronized fun issue(now: Long, uri: String, filename: String?, method: String, position: Long, length: Long,
                            role:PlanVRequestRole=PlanVRequestRole.UNCLASSIFIED, receipt:OptionalGroupReceipt?=null): Request {
        val at = phase
        val resource = PlanVTransportSchedule.digest((resourceSalt + "\u0000" + uri).toByteArray()).take(32)
        val kind = when (filename?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
            "m3u8", "mpd" -> "MANIFEST"
            "vtt", "ttml" -> "TEXT"
            "m4s", "m4v", "m4a", "mp4", "ts", "aac" -> "MEDIA_OR_INIT"
            else -> "UNKNOWN"
        }
        val worker = when (Thread.currentThread().name) {
            "GrandVisorVodWarm" -> "PREFETCH"
            "GrandVisorVodFetch" -> "FOREGROUND_FETCH"
            else -> "UNCLASSIFIED"
        }
        issued[at.ordinal]++
        issuedRoles[at.ordinal][role.ordinal]++
        return Request(++sequence, at, now, resource, kind, position, length, method, worker,role,receipt)
    }
    fun response(request: Request, effectiveUri: String?, validators: List<String>) {
        if(bodyIdentityEnabled && request.method=="GET" && effectiveUri!=null) {
            request.bodyDigest=MessageDigest.getInstance("SHA-256").also {
                it.update((resourceSalt+"\u0000"+effectiveUri+"\u0000"+request.position+"\u0000"+request.length+"\u0000").toByteArray())
            }
        }
        val tag=validators.singleOrNull()?.trim() ?: return
        if(effectiveUri==null || tag.length<2 || tag.first()!='"' || tag.last()!='"')return
        request.responseEntity=PlanVTransportSchedule.digest((resourceSalt+"|"+effectiveUri+"|"+tag).toByteArray()).take(32)
        request.bodyDigest=null // Existing strong ETag proof needs no body hashing.
    }
    fun bodyChunk(request:Request,buffer:ByteArray,offset:Int,count:Int) {
        val digest=request.bodyDigest ?: return
        if(count<=0 || request.bodyDigestBytes+count>MAX_BODY_DIGEST_BYTES) { request.bodyDigest=null;return }
        while(true) {
            val used=bodyBudgetUsed.get()
            if(count.toLong()>MAX_BODY_DIGEST_ATTEMPT_BYTES-used) { request.bodyDigest=null;return }
            if(bodyBudgetUsed.compareAndSet(used,used+count))break
        }
        val start=System.nanoTime()
        digest.update(buffer,offset,count)
        request.bodyDigestTimeNs+=(System.nanoTime()-start).coerceAtLeast(0)
        request.bodyDigestBytes+=count
    }
    @Synchronized fun finish(request: Request, actual: String, bytes: Long, status: Int,
                             outcome: String, expectedLength: Long, now: Long) {
        val result = if (outcome=="COMPLETE" && request.method=="GET" && expectedLength>=0 && bytes!=expectedLength)
            "BODY_LENGTH_MISMATCH" else outcome
        val digest=request.bodyDigest
        request.bodyDigest=null
        if(request.responseEntity==null && digest!=null && result=="COMPLETE" && request.method=="GET" &&
            request.fallback==null && status in 200..299 && expectedLength>0 && bytes==expectedLength && request.bodyDigestBytes==bytes) {
            val hex="0123456789abcdef"
            request.responseEntity="body:"+buildString { for(b in digest.digest()) { append(hex[(b.toInt() and 255) ushr 4]);append(hex[b.toInt() and 15]) } }
        }
        closed[request.phase.ordinal]++
        closedRoles[request.phase.ordinal][request.role.ordinal]++
        if (completed.size < MAX_REQUESTS)
            completed += Finished(request, PlanVTransportSchedule.actual(actual), bytes, status, result, expectedLength, now,
                request.role==PlanVRequestRole.SPECULATIVE && request.optionalReceipt?.isRetired()==true)
        else overflow = true
    }
    private data class Snapshot(val rows:List<Finished>,val counts:Pair<LongArray,LongArray>,val lost:Boolean,
                                val roles:Pair<List<LongArray>,List<LongArray>>)
    fun snapshot(): JSONObject {
        val (rows, counts, lost, roles) = synchronized(this) {
            Snapshot(completed.toList(), issued.copyOf() to closed.copyOf(), overflow,
                issuedRoles.map{it.copyOf()} to closedRoles.map{it.copyOf()})
        }
        // Freeze the proof once per row so a concurrent owner retirement
        // cannot make aggregate and individual evidence disagree.
        val retiredProof=rows.associate { it.request.sequence to
            (it.ownerRetiredAtClose && it.request.role==PlanVRequestRole.SPECULATIVE && it.request.fallback==null && it.request.optionalReceipt?.expectedRetired(it.outcome)==true) }
        fun stamp(value: Long): Any = if (value > 0) value else JSONObject.NULL
        val groups = synchronized(this) { groupEvidence.toList() }
        val phases = JSONObject()
        for (stage in Phase.entries) {
            val own = rows.filter { it.request.phase == stage }
            val retiredOptional=own.filter { retiredProof[it.request.sequence]==true }
            val relevant=own.filterNot { retiredProof[it.request.sequence]==true }
            val media = relevant.filter { it.bytes > 0 && it.request.method == "GET" }
            val complete = media.filter { it.outcome == "COMPLETE" && it.request.fallback == null && arm.accepts(it.protocol) }
            val issues = counts.first[stage.ordinal]
            val finishes = counts.second[stage.ordinal]
            val qualified = !lost && issues == finishes && complete.isNotEmpty() &&
                relevant.all { it.outcome == "COMPLETE" && it.status in 200..299 && it.request.fallback == null && arm.accepts(it.protocol) &&
                    (it.request.method != "GET" || (it.expectedLength >= 0 && it.bytes == it.expectedLength)) }
            val cohort = relevant.map { "${it.request.resource}:${it.request.method}:${it.request.position}:${it.request.length}:${it.bytes}:${it.request.responseEntity}" }.sorted()
            val retiredCohort=retiredOptional.map {
                "${it.request.resource}:${it.request.method}:${it.request.position}:${it.request.length}:RETIRED_NEVER_PROMOTED"
            }.sorted()
            val byRole=JSONObject()
            for(role in PlanVRequestRole.entries) {
                val roleRows=own.filter{it.request.role==role}
                val retired=roleRows.count{retiredProof[it.request.sequence]==true}
                byRole.put(role.name,JSONObject().put("issued",roles.first[stage.ordinal][role.ordinal])
                    .put("closed",roles.second[stage.ordinal][role.ordinal])
                    .put("open",roles.first[stage.ordinal][role.ordinal]-roles.second[stage.ordinal][role.ordinal])
                    .put("incomplete",roleRows.count{it.outcome!="COMPLETE"})
                    .put("exactRetiredOptionalCancellations",retired)
                    .put("retirementProof",if(retired>0)"EXACT_OWNER_SEALED_FOR_COUNTED_CANCELLATIONS" else "UNKNOWN"))
            }
            phases.put(stage.name, JSONObject().put("issued", issues).put("closed", finishes).put("roles",byRole)
                .put("matchedNonempty", complete.size).put("qualified", qualified)
                .put("actualProtocols",JSONArray(complete.map{it.protocol}.distinct().sorted()))
                .put("strongEntityProof",qualified && relevant.all { it.request.responseEntity!=null })
                .put("retiredOptionalCount",retiredOptional.size)
                .put("retiredOptionalCohort",PlanVTransportSchedule.digest(retiredCohort.joinToString("|").toByteArray()))
                .put("resourceCohort", if (qualified) PlanVTransportSchedule.digest(cohort.joinToString("|").toByteArray()) else JSONObject.NULL))
        }
        return JSONObject().put("block",block).put("attempt",attempt).put("arm",arm.name)
            .put("requestedProviderVersion",providerVersion ?: JSONObject.NULL).put("phases",phases)
            .put("fetchGroups",JSONArray(groups)).put("requestCapacity",MAX_REQUESTS).put("overflow",lost)
            .put("requestClock","ELAPSED_REALTIME_NANOSECONDS").put("bodyIdentityOptIn",bodyIdentityEnabled)
            .put("bodyIdentityScope","DIAGNOSTIC_ONLY_NOT_CACHE_AUTHORITY")
            .put("bodyDigestMaxBytesPerRequest",MAX_BODY_DIGEST_BYTES)
            .put("bodyDigestMaxBytesPerAttempt",MAX_BODY_DIGEST_ATTEMPT_BYTES).put("bodyDigestBytes",bodyBudgetUsed.get())
            .put("bodyDigestUpdateNs",rows.sumOf { it.request.bodyDigestTimeNs }).put("requests", JSONArray().also { out ->
                for (row in rows) with(row.request) {
                    out.put(JSONObject().put("id",sequence).put("phase",phase.name).put("resource",resource)
                        .put("serverAdvertisedH3",serverAdvertisedH3 ?: JSONObject.NULL).put("responseEntity",responseEntity ?: JSONObject.NULL).put("kind",kind).put("worker",worker).put("role",role.name).put("method",method).put("position",position).put("length",length)
                        .put("issuedNs",issuedNs).put("dnsStartNs",stamp(dnsStartNs)).put("dnsEndNs",stamp(dnsEndNs))
                        .put("connectStartNs",stamp(connectStartNs)).put("connectEndNs",stamp(connectEndNs))
                        .put("tlsStartNs",stamp(tlsStartNs)).put("tlsEndNs",stamp(tlsEndNs))
                        .put("acquisitionWithoutConnect",acquiredConnectionWithoutConnect ?: JSONObject.NULL)
                        .put("nativeAdmissionNs",nativeAdmissionNs ?: JSONObject.NULL).put("nativeSendToHeadersNs",nativeHeadersWaitNs ?: JSONObject.NULL)
                        .also { nativeSpans?.writeTo(it) }
                        .put("responseHeadersNs",stamp(headersNs)).put("openEndNs",stamp(openEndNs))
                        .put("firstConsumerReadNs",stamp(firstReadNs)).put("lastConsumerReadNs",stamp(lastReadNs))
                        .put("closedNs",row.closeNs).put("provider",provider).put("actualProviderVersion",actualProviderVersion ?: JSONObject.NULL).put("actualProtocol",row.protocol)
                        .put("fallback",fallback ?: JSONObject.NULL).put("responseCode",row.status.takeIf { it > 0 } ?: JSONObject.NULL)
                        .put("bytes",row.bytes).put("expectedLength",row.expectedLength).put("outcome",row.outcome)
                        .put("optionalRetirementProof",if(retiredProof[sequence]==true)
                            "EXACT_OWNER_SEALED" else "UNKNOWN"))
                }
            })
    }
    companion object { private const val MAX_REQUESTS = 2048; private const val MAX_BODY_DIGEST_BYTES = 64L*1024*1024; private const val MAX_BODY_DIGEST_ATTEMPT_BYTES = 128L*1024*1024 }
}
