package app.grandvisor.tiled

import android.os.SystemClock
import app.grandvisor.PlanRMediaTransport
import app.grandvisor.PlanRHttpStatus
import app.grandvisor.PlanRProduction
import app.grandvisor.PlanRProductionProfile
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Optional real clear CMAF range comparison. A single small range discovers
 * exact entity size and a strong ETag. Subsequent ranges carry If-Range and
 * must prove the same entity, URI, extent and identity encoding. The ordinary
 * clear-media validation and composition gates still run. Never split DRM
 * media, license/auth requests, arbitrary URLs, speculative work or an
 * entity which doesn't provide strong range proof. */
internal object PlanRRangeReader {
    private const val PROBE=64*1024
    private const val MIN_MEDIA=256*1024
    private val admission=Semaphore(1)
    private const val NEGATIVE_TTL_MS = 15_000L
    private const val MAX_NEGATIVE_ENTITIES = 24
    private data class ProbeKey(val uri: android.net.Uri, val offset: Long, val length: Long)
    private class NegativeProbe(
        val factory: DataSource.Factory, val key: ProbeKey, val expiresAt: Long,
    )
    private val negativeProbes = java.util.WeakHashMap<PlanRProduction.Trial, MutableList<NegativeProbe>>()

    private fun previouslyDeclined(trial: PlanRProduction.Trial, factory: DataSource.Factory, key: ProbeKey): Boolean =
        synchronized(negativeProbes) {
            val entries = negativeProbes[trial] ?: return@synchronized false
            val now = SystemClock.elapsedRealtime()
            entries.removeAll { it.expiresAt <= now }
            entries.any { it.factory === factory && it.key == key }
        }

    private fun rememberDecline(trial: PlanRProduction.Trial, factory: DataSource.Factory, key: ProbeKey) {
        synchronized(negativeProbes) {
            val now = SystemClock.elapsedRealtime()
            val entries = negativeProbes.getOrPut(trial) { mutableListOf() }
            entries.removeAll { it.expiresAt <= now || (it.factory === factory && it.key == key) }
            if (entries.size >= MAX_NEGATIVE_ENTITIES) entries.removeAt(0)
            entries.add(NegativeProbe(factory, key, now + NEGATIVE_TTL_MS))
        }
    }
    /** Explicit clear-replay diagnostic. No response may enter the player,
     * compressed cache or a cold-add timing cohort. */
    enum class Verified { FULL, RANGE }
    fun checkCamera(factory: DataSource.Factory, uri: android.net.Uri, phaseUs: Long,
                    durationUs: Long, control:Boolean, verified:(Verified)->Unit = {}, current: () -> Boolean): String {
        if (uri.scheme != "https") return "UNSUPPORTED_URI"
        if (!admission.tryAcquire()) return "RANGE_LANE_BUSY"
        val start=SystemClock.elapsedRealtime()
        try {
            if (!current()) return "STALE phase=BEFORE_OPEN"
            val spec=DataSpec.Builder().setUri(uri).build()
            if (control) return measureFull(factory,spec,phaseUs,durationUs,start,current,verified)
            val prefix=readPart(factory,spec,0,8192)
            val at=SystemClock.elapsedRealtime()
            val probe=try { CameraRangeIndex.probe(prefix.bytes,prefix.total,phaseUs,durationUs) }
                finally { prefix.bytes.fill(0) } ?: return "PREFIX_UNSUPPORTED"
            if (!current()) return "STALE phase=AFTER_PREFIX"
            val plan=probe.window
            // Still diagnostic. A prefix read on the choice path costs a
            // second round trip and can never be promoted to a cold pass.
            val body=readPart(factory,spec,plan.offset,plan.size,prefix.total,prefix.tag)
            try {
                if (!current()) return "STALE phase=AFTER_RANGE"
                verified(Verified.RANGE)
                return "RANGE_VERIFIED prefixMs=${at-start} rangeMs=${SystemClock.elapsedRealtime()-at} " +
                    "samples=${plan.first}..${plan.end-1}/${plan.count} bytes=${plan.size}/${prefix.total} " +
                    "prefixPrepared=true totalMs=${SystemClock.elapsedRealtime()-start} requests=2 " +
                    "nextSync=${probe.nextSync} continuation=UNPROVEN decision=DIAGNOSTIC_ONLY"
            } finally { body.bytes.fill(0) }
        } catch (failure:Unsupported) { return failure.reason }
        catch (failure:IOException) { return "TRANSPORT_${failure.javaClass.simpleName}" }
        finally { admission.release() }
    }

    // Time the progressive byte threshold and EOF on the SAME ordinary
    // request. Keep just 8 KiB. A threshold is not proof of decoding.
    private fun measureFull(factory:DataSource.Factory,spec:DataSpec,phaseUs:Long,durationUs:Long,
                            start:Long,current:()->Boolean, verified:(Verified)->Unit):String {
        val source=factory.createDataSource()
        val buffer=ByteArray(8192)
        try {
            val total=source.open(spec)
            val code=(source as? PlanRHttpStatus)?.planRResponseCode() ?: (source as? HttpDataSource)?.responseCode
            val unsupported = when {
                code != 200 -> "STATUS_NOT_200"
                source.uri != spec.uri -> "FINAL_URI_CHANGED"
                total !in 8192L..2_097_152L -> "BODY_SIZE_UNSUPPORTED"
                header(source.responseHeaders,"Content-Range") != null -> "UNEXPECTED_CONTENT_RANGE"
                header(source.responseHeaders,"Content-Encoding")?.equals("identity",true) == false -> "CONTENT_ENCODING"
                header(source.responseHeaders,"Content-Length")?.toLongOrNull() != total -> "LENGTH_MISMATCH"
                else -> null
            }
            if (unsupported != null) return "FULL_UNSUPPORTED reason=$unsupported"
            var read=0
            var first=-1L
            var threshold=-1L
            var entryMs=-1L
            var pairMs=-1L
            var probe:CameraRangeIndex.Probe?=null
            var end=-1L
            while (read<total) {
                if (!current()) return "STALE phase=GET_BODY"
                if (Thread.currentThread().isInterrupted) return "STALE phase=READ_INTERRUPTED"
                val off=if (read<buffer.size) read else 0
                val want=minOf(buffer.size-off,total.toInt()-read)
                val count=source.read(buffer,off,want)
                if (count !in 1..want) return "FULL_INCOMPLETE"
                read+=count
                val now=SystemClock.elapsedRealtime()-start
                if (first<0) first=now
                if (read==buffer.size) {
                    probe=CameraRangeIndex.probe(buffer,total,phaseUs,durationUs)
                    probe?.window?.let { end=it.offset+it.size }
                }
                probe?.let {
                    if (entryMs<0 && read>=it.firstEnd) entryMs=now
                    if (pairMs<0 && read>=it.pairEnd) pairMs=now
                }
                if (end>0 && threshold<0 && read>=end) threshold=now
            }
            if (!current()) return "STALE phase=BEFORE_EOF"
            if (source.read(buffer,0,1) != C.RESULT_END_OF_INPUT) return "FULL_UNVERIFIED reason=MISSING_EOF"
            if (!current()) return "STALE phase=AFTER_EOF"
            verified(Verified.FULL)
            return "FULL_VERIFIED firstByteMs=$first windowAvailableMs=$threshold " +
                "fullMs=${SystemClock.elapsedRealtime()-start} windowEnd=$end bytes=$read " +
                "entryBytesMs=$entryMs pairBytesMs=$pairMs requests=1 motion=UNVERIFIED"
        } finally {
            buffer.fill(0)
            source.close()
        }
    }

    private class Unsupported(val reason:String):IOException("Exact strong-ETag range response unavailable")
    internal data class Extent(val start:Long,val end:Long,val total:Long)
    private data class Part(val bytes:ByteArray,val total:Long,val tag:String,val expiry:Long)

    internal fun extent(value:String?):Extent?{
        val match=value?.let{Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$").matchEntire(it)}?:return null
        val start=match.groupValues[1].toLongOrNull()?:return null
        val end=match.groupValues[2].toLongOrNull()?:return null
        val total=match.groupValues[3].toLongOrNull()?:return null
        return if(start>=0&&end>=start&&total>end)Extent(start,end,total)else null
    }
    internal fun strongTag(value:String?):String?=value?.takeIf{
        it.length in 2..1024&&it.first()=='"'&&it.last()=='"'&&
            it.substring(1,it.lastIndex).none{c->c=='"'||c.code<33||c.code==127}
    }
    private fun header(headers:Map<String,List<String>>,name:String):String?{
        val values=headers.filterKeys{it.equals(name,true)}.values.flatten()
        if(values.size>1)throw Unsupported("DUPLICATE_HEADER")
        return values.singleOrNull()?.trim()
    }
    private fun readPart(factory:DataSource.Factory,spec:DataSpec,offset:Long,length:Int,
                         entity:Long?=null,tag:String?=null,cacheMetadata:Boolean=false):Part{
        val request=spec.buildUpon().setPosition(offset).setLength(length.toLong()).apply{
            if(tag!=null)setHttpRequestHeaders(spec.httpRequestHeaders+("If-Range" to tag))
        }.build()
        val source=factory.createDataSource()
        var buffer:ByteArray?=null
        var closed=false
        try{
            val requestStart = if (cacheMetadata) SystemClock.elapsedRealtime() else 0L
            val opened=source.open(request)
            val responseStart = if (cacheMetadata) SystemClock.elapsedRealtime() else 0L
            // Do not accept a fabricated Content-Range on a 200 response.
            val status=(source as? PlanRHttpStatus)?.planRResponseCode()?: (source as? HttpDataSource)?.responseCode?:-1
            if (status != 206) throw Unsupported(if (status == 200) "RANGE_IGNORED" else "STATUS_NOT_206")
            val headers=source.responseHeaders
            val range=extent(header(headers,"Content-Range"))?:throw Unsupported("CONTENT_RANGE_INVALID")
            val identity=strongTag(header(headers,"ETag"))?:throw Unsupported("STRONG_ETAG_MISSING")
            val encoding=header(headers,"Content-Encoding")
            val declared=header(headers,"Content-Length")
            if(source.uri!=spec.uri||range.start!=offset||range.end!=Math.addExact(offset,length.toLong()-1)||
                entity!=null&&range.total!=entity||tag!=null&&identity!=tag||
                encoding!=null&&!encoding.equals("identity",true)||
                declared!=null&&declared.toLongOrNull()!=length.toLong()||
                opened>=0&&opened!=length.toLong())throw Unsupported("ENTITY_OR_EXTENT_MISMATCH")
            val ttl = if (cacheMetadata) ArchiveResponseFreshness.evaluate(headers,
                responseDelayMs = responseStart - requestStart).ttlMs else 0L
            val expiry = if (ttl > 0) responseStart + ttl else 0L
            val bytes=ByteArray(length);buffer=bytes
            var read=0
            while(read<length){
                if(Thread.currentThread().isInterrupted)throw InterruptedIOException("Range cancelled")
                val count=source.read(bytes,read,length-read)
                if(count<=0||count>length-read)throw Unsupported("EARLY_EOF_OR_EXCESS")
                read+=count
            }
            // A successful DataSpec range must be exhausted exactly.
            if(source.read(ByteArray(1),0,1)!=C.RESULT_END_OF_INPUT)throw Unsupported("TRAILING_BYTES")
            source.close();closed=true
            buffer=null
            return Part(bytes,range.total,identity,expiry)
        }finally{
            try{if(!closed)source.close()}finally{buffer?.fill(0)}
        }
    }
    // Two optional reads at most, no queue and no wait on the programme loader.
    // If the same authorized HTTP representation cannot be proved, the original
    // uninterrupted GET and the complete CMAF parser remain authoritative.
    private val tails by lazy {
        ThreadPoolExecutor(0,2,8L,TimeUnit.SECONDS,java.util.concurrent.SynchronousQueue<Runnable>(),
            java.util.concurrent.ThreadFactory { work -> Thread(work,"GrandVisorIndex").apply { isDaemon=true } })
    }
    internal fun suffixIdentity(headers:Map<String,List<String>>, size:Int, status:Int):String? {
        if (status!=200 || size<=0) return null
        return try {
            if (header(headers,"Content-Length")?.toLongOrNull()!=size.toLong() ||
                header(headers,"Content-Range")!=null ||
                header(headers,"Content-Encoding")?.equals("identity",true)==false ||
                header(headers,"Accept-Ranges")?.equals("bytes",true)==false) null
            else strongTag(header(headers,"ETag"))
        } catch (_: Unsupported) { null }
    }

    // A strong validator does not require a second request. Prove the
    // exact body first. Native code still validates the isolated moof/mdat.
    internal fun singleBody(headers: Map<String,List<String>>, size: Int, status: Int): Boolean = try {
        status == 200 && size > 0 && header(headers,"Content-Length")?.toLongOrNull() == size.toLong() &&
            header(headers,"Content-Encoding")?.equals("identity",true) != false &&
            header(headers,"Content-Range") == null && header(headers,"Transfer-Encoding") == null &&
            header(headers,"ETag").let { it == null || strongTag(it)!=null }
    } catch (_: Exception) { false }

    internal class SuffixEvidence(val singleBody: Boolean, val tag: String?)

    // Read response metadata on its socket owner. Prefix processing may
    // continue after the source has moved on to another read or closed.
    fun suffixEvidence(spec: DataSpec, source: DataSource, total: Int): SuffixEvidence? = try {
        val status = (source as? PlanRHttpStatus)?.planRResponseCode() ?: (source as? HttpDataSource)?.responseCode ?: -1
        if (source.uri != spec.uri) null else {
            val headers = source.responseHeaders
            SuffixEvidence(singleBody(headers, total, status), suffixIdentity(headers, total, status))
        }
    } catch (_: Exception) { null }

    fun requestSuffix(factory:DataSource.Factory, spec:DataSpec, evidence:SuffixEvidence,
                      total:Int, offset:Int, observer:ProgressiveReadObserver):java.util.concurrent.Future<*>? {
        if (total-offset !in 8..4096 || spec.position!=0L || spec.length!=C.LENGTH_UNSET.toLong() ||
            spec.httpMethod!=DataSpec.HTTP_METHOD_GET || spec.httpBody!=null || spec.uri.scheme!="https" ||
            spec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP) || spec.httpRequestHeaders.keys.any {
                it.equals("Range",true) || it.startsWith("If-",true)
            } || !observer.acceptsTail()) return null
        fun record(reason:String) {
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanS",
                "A7_SUFFIX result=$reason bytes=${total-offset}")
        }
        return try {
            if (evidence.singleBody && observer.singleBody(offset)) {
                record("SINGLE_BODY")
                return null
            }
            if (observer is CameraPrefixObserver ||
                observer is ProgressiveNetworkCapture.Feed && !observer.allowsSuffixRead()) return null
            val tag=evidence.tag
            if (tag==null) {
                record("NO_STABLE_ENTITY")
                return null
            }
            val optional=DataSource.Factory {
                when(factory) {
                    is app.grandvisor.MediaOriginRecovery.Factory -> factory.create(true,
                        playbackReadCancelled={ !observer.acceptsTail() })
                    is PickerArchiveAccess -> factory.create(true,
                        playbackReadCancelled={ !observer.acceptsTail() })
                    else -> factory.createDataSource()
                }
            }
            tails.submit(Runnable {
                if (!observer.acceptsTail()) return@Runnable
                try {
                    val bytes=readPart(optional,spec,offset.toLong(),total-offset,total.toLong(),tag).bytes
                    try { if (observer.acceptsTail()) observer.tail(bytes) else record("SUPERSEDED") }
                    finally { bytes.fill(0) }
                } catch (_: Exception) { record("FULL_RESPONSE") }
            })
        } catch (_: java.util.concurrent.RejectedExecutionException) { record("BUSY"); null }
          catch (_: Exception) { record("UNAVAILABLE"); null }
    }

    fun tryRead(factory:DataSource.Factory,spec:DataSpec,limit:Int,cacheMetadata:Boolean,
                trial:PlanRProduction.Trial):CmafHttpReader.Response?{
        val parts=when(trial.profile){
            PlanRProductionProfile.RANGE_2->2
            PlanRProductionProfile.RANGE_4->4
            else->return null
        }
        fun declined(reason:String):CmafHttpReader.Response?{trial.rangeDeclined(reason);return null}
        if(!trial.rangeProbeAllowed())return declined("PROBE_BUDGET_EXHAUSTED")
        if(spec.httpMethod!=DataSpec.HTTP_METHOD_GET||spec.httpBody!=null||spec.uri.scheme!="https"||
            spec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)||spec.httpRequestHeaders.keys.any{
                it.equals("Range",true)||it.equals("If-Range",true)||it.equals("If-Match",true)||
                    it.equals("If-None-Match",true)||it.equals("If-Modified-Since",true)
            }||spec.length in 1L until MIN_MEDIA.toLong()||limit<MIN_MEDIA||
            spec.length==C.LENGTH_UNSET.toLong()&&spec.position!=0L)return declined("REQUEST_INELIGIBLE")
        // Factory identity keeps authorization separate. Caller-supplied
        // request headers can change representation, so bypass the cache for them.
        val probeKey = if (spec.httpRequestHeaders.isEmpty()) ProbeKey(spec.uri, spec.position, spec.length) else null
        if (probeKey != null && previouslyDeclined(trial, factory, probeKey))
            return declined("RECENT_EXACT_RANGE_DECLINE")
        val context=PlanRMediaTransport.context()?:return declined("NO_CONTEXT")
        val h=runCatching{NativeStitchingDeviceBudget.sample(context)}.getOrNull()?:return declined("HEADROOM_UNKNOWN")
        if(h.lowRam||h.lowMemory||NativeStitchingDeviceBudget.observePressure(h))return declined("DEVICE_PRESSURE")
        if(!admission.tryAcquire())return declined("RANGE_LANE_BUSY")
        if(!trial.rangeProbeAllowed()){admission.release();return declined("PROBE_BUDGET_EXHAUSTED")}
        val forecast=2L*(spec.length.takeIf{it>0}?:limit.toLong())+PROBE
        val reservation=SpeculativeMemoryAdmission.process.tryReserve(forecast,SpeculativeMemoryAdmission.limit(h))
        if(reservation==null){admission.release();return declined("MEMORY_ADMISSION")}
        val retained=ArrayList<Part>()
        val aborted=java.util.concurrent.atomic.AtomicBoolean(false)
        var executor:ThreadPoolExecutor?=null
        var batch:ArchiveFetchBatch<Part>?=null
        var deferredRetirement=false
        var assembled:ByteArray?=null
        var discoveryComplete = false
        try{
            val first=readPart(factory,spec,spec.position,PROBE,cacheMetadata=cacheMetadata)
            discoveryComplete = true
            retained.add(first)
            val count=spec.length.takeIf{it>0}?:first.total
            if(count !in MIN_MEDIA.toLong()..limit.toLong()||
                Math.addExact(spec.position,count)>first.total)throw Unsupported("ENTITY_SIZE_INELIGIBLE")
            val remaining=count-PROBE
            // The discovery probe is not a concurrent range. Use exactly
            // two/four independent lanes over the remainder.
            val lanes=parts
            val pool=ThreadPoolExecutor(lanes,lanes,1L,TimeUnit.SECONDS,
                ArrayBlockingQueue<Runnable>(lanes),{task->Thread(task,"PitwallPlanRRange").apply{isDaemon=true}})
            executor=pool
            val group=ArchiveFetchBatch<Part>(pool,lanes);batch=group
            val begin=System.nanoTime()
            for(i in 0 until lanes){
                val start=PROBE+remaining*i/lanes
                val end=PROBE+remaining*(i+1)/lanes
                group.submit(i){
                    if(aborted.get()||Thread.currentThread().isInterrupted)throw InterruptedIOException("Range cancelled")
                    val part=readPart(factory,spec,Math.addExact(spec.position,start),(end-start).toInt(),
                        first.total,first.tag,cacheMetadata)
                    synchronized(retained){
                        if(aborted.get()||Thread.currentThread().isInterrupted){
                            part.bytes.fill(0);throw InterruptedIOException("Range cancelled")
                        }
                        retained.add(part)
                    }
                    part
                }
            }
            val result=group.awaitAll{(TimeUnit.SECONDS.toNanos(25)-(System.nanoTime()-begin)).coerceAtLeast(0L)}
            val output=ByteArray(count.toInt());assembled=output
            var offset=0
            for(part in listOf(first)+result){
                part.bytes.copyInto(output,offset);offset+=part.bytes.size
            }
            if(offset!=output.size)throw Unsupported("ASSEMBLED_EXTENT_MISMATCH")
            val framing=CmafStreamingFraming(limit)
            framing.accept(output,0,output.size);framing.finish()
            if(Thread.currentThread().isInterrupted)throw InterruptedIOException("Range cancelled")
            val expiry = minOf(first.expiry, result.minOf { it.expiry })
            val ttl = if (expiry > 0) (expiry - SystemClock.elapsedRealtime()).coerceAtLeast(0) else 0L
            val freshness = when {
                ttl > 0 -> ArchiveResponseFreshness.Outcome.FRESH
                cacheMetadata -> ArchiveResponseFreshness.Outcome.EXPIRED
                else -> ArchiveResponseFreshness.Outcome.NOT_REQUESTED
            }
            trial.ranges(true)
            android.util.Log.i("PitwallPlanR","PLAN_R_RANGE_ASSEMBLED trial=${trial.id} parallelRanges=$parts discoveryRanges=1 bytes=${output.size} exactEntity=true")
            assembled=null
            return CmafHttpReader.Response(spec.uri, output, output.size.toLong(), ttl, null, expiry, freshness)
        }catch(error:Exception){
            aborted.set(true);batch?.cancel()
            val causes=generateSequence(error as Throwable){it.cause}.take(16).toList()
            if(Thread.currentThread().isInterrupted||causes.any { it is InterruptedException ||
                (it is InterruptedIOException && it !is java.net.SocketTimeoutException) }){
                Thread.currentThread().interrupt();throw InterruptedIOException("Range capture cancelled")
            }
            // Never amplify CDN throttling or transient connection failures
            // with an immediate second ordinary download.
            if(causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().any{it.responseCode in setOf(401,403,429,503)}||
                app.grandvisor.NetworkRetryBudget.isTransient(error))throw error
            val rejected=causes.filterIsInstance<Unsupported>().firstOrNull()
            val reason=rejected?.reason?:error.javaClass.simpleName
            if (!discoveryComplete && probeKey != null && reason in
                setOf("RANGE_IGNORED", "CONTENT_RANGE_INVALID", "STRONG_ETAG_MISSING")) {
                rememberDecline(trial, factory, probeKey)
            }
            trial.rangeDeclined(reason,proofFailure=rejected!=null)
            android.util.Log.i("PitwallPlanR","PLAN_R_RANGE_DECLINED trial=${trial.id} reason=$reason")
            return null
        }finally{
            aborted.set(true);batch?.cancel();executor?.shutdownNow()
            synchronized(retained){retained.forEach{it.bytes.fill(0)};retained.clear()}
            assembled?.fill(0)
            val pool=executor
            if(pool!=null){
                val interrupted=Thread.interrupted()
                try{
                    if(!pool.awaitTermination(9L,TimeUnit.SECONDS)){
                        // Do not release the byte/connection reservation while
                        // a cancelled worker still owns its transport/array.
                        deferredRetirement=true
                        Thread({
                            try{while(!pool.awaitTermination(30L,TimeUnit.SECONDS))Unit}
                            finally{reservation.close();admission.release()}
                        },"PitwallPlanRRangeRetire").apply{isDaemon=true;start()}
                        throw IOException("Range transport retirement unconfirmed")
                    }
                }catch(error:InterruptedException){
                    deferredRetirement=true
                    Thread({
                        try{while(!pool.awaitTermination(30L,TimeUnit.SECONDS))Unit}
                        finally{reservation.close();admission.release()}
                    },"PitwallPlanRRangeRetire").apply{isDaemon=true;start()}
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Range retirement interrupted")
                }finally{if(interrupted)Thread.currentThread().interrupt()}
            }
            if(!deferredRetirement){reservation.close();admission.release()}
        }
    }
}
