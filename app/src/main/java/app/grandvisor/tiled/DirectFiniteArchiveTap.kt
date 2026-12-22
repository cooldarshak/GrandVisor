package app.grandvisor.tiled

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Reuse an exact, already authorized direct-player clear replay response for
 * a subsequent composition. This is an optional observer, never a substitute
 * for Media3's network, decoder, DRM or playback path. */
internal class DirectFiniteArchiveTap(
    private val context:Context,
    private val scope:FiniteArchiveMetadataReuse.Scope,
    private val now:()->Long={android.os.SystemClock.elapsedRealtime()},
):AutoCloseable{
    private data class Resource(val uri:String,val offset:Long,val length:Long)
    private data class Candidate(val playlist:HlsMediaPlaylist,val map:Resource,
                                 val segment:HlsMediaPlaylist.Segment?)
    private data class Index(val playlist:HlsMediaPlaylist,val resources:Map<Resource,Candidate>)
    @Volatile private var playlist:HlsMediaPlaylist?=null
    @Volatile private var closed=false
    @Volatile private var index:Index?=null

    fun manifest(value:Any?){
        if(closed)return
        val next=(value as? HlsManifest)?.mediaPlaylist
        // The loader, not the main looper, examines each finite rendition.
        val eligible=next?.takeIf{it.hasEndTag&&it.segments.size in 1..4096}
        if(playlist!==eligible){playlist=eligible;index=null}
    }
    @Synchronized private fun candidate(spec:DataSpec):Candidate?{
        if(closed||!app.grandvisor.PlanRProduction.reuse)return null
        val p=playlist?:return null
        if(spec.httpMethod!=DataSpec.HTTP_METHOD_GET||spec.httpBody!=null||
            spec.httpRequestHeaders.isNotEmpty()||spec.uri.scheme!="https")return null
        if(index?.playlist!==p){
            val resources=HashMap<Resource,Candidate>()
            val ambiguous=HashSet<Resource>()
            fun add(key:Resource,value:Candidate){
                if(key in ambiguous)return
                val previous=resources[key]
                if(previous!=null&&(previous.segment!==value.segment||previous.map!=value.map)){
                    resources.remove(key);ambiguous.add(key)
                }else resources[key]=value
            }
            if(p.tags.none{it.startsWith("#EXT-X-SESSION-KEY:")||
                    it.startsWith("#EXT-X-KEY:")&&!it.contains("METHOD=NONE")}){
                for(segment in p.segments){
                    val map=segment.initializationSegment?:continue
                    if(segment.hasGapTag||segment.drmInitData!=null||segment.fullSegmentEncryptionKeyUri!=null||
                        map.drmInitData!=null||map.fullSegmentEncryptionKeyUri!=null)continue
                    val init=Resource(UriUtil.resolveToUri(p.baseUri,map.url).toString(),
                        map.byteRangeOffset,map.byteRangeLength)
                    add(init,Candidate(p,init,null))
                    val key=Resource(UriUtil.resolveToUri(p.baseUri,segment.url).toString(),
                        segment.byteRangeOffset,segment.byteRangeLength)
                    add(key,Candidate(p,init,segment))
                }
            }
            if(closed||playlist!==p)return null
            index=Index(p,resources)
        }
        return index?.takeIf{it.playlist===p}?.resources?.get(Resource(spec.uri.toString(),spec.position,spec.length))
    }

    private class Capture(val candidate:Candidate,val bytes:ByteArray,val expires:Long,
                          val ticket:Long,val budget:Long,val reservation:AutoCloseable):AutoCloseable{
        private val retired=java.util.concurrent.atomic.AtomicBoolean()
        var used=0
        init{app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,bytes.size.toLong())}
        override fun close(){
            if(!retired.compareAndSet(false,true))return
            try{bytes.fill(0);app.grandvisor.MediaMemoryAccounting.process.record(this,
                app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,0L)}
            finally{reservation.close()}
        }
    }
    private fun admit(source: DataSource, spec: DataSpec, size: Long, startedAtMs: Long): Capture? {
        val p=playlist?:return null
        if(closed||!p.hasEndTag||source.uri!=spec.uri)return null
        if(!app.grandvisor.PlanRProduction.reuse || spec.httpMethod!=DataSpec.HTTP_METHOD_GET || spec.httpBody!=null ||
            spec.uri.scheme!="https" || spec.httpRequestHeaders.isNotEmpty() || size !in 1..MAX_CAPTURE)return null
        val indexed=index?.takeIf{it.playlist===p}
        val known=if(indexed==null)null else indexed.resources[Resource(spec.uri.toString(),spec.position,spec.length)] ?: return null
        if(known!=null && known.segment==null && size>64*1024)return null
        val receivedAtMs = now()
        val ttl = directResponseFreshness(source.responseHeaders, spec.position, spec.length, size,
            responseDelayMs = receivedAtMs - startedAtMs,
            boundRequestVariants = (source as? ArchiveRequestVariantEvidence)?.boundArchiveVariants().orEmpty())
        if(ttl<=0||size !in 1..MAX_CAPTURE)return null
        val ticket=scope.fragmentTicket()?:return null
        val headroom=NativeStitchingDeviceBudget.sample(context)?:return null
        if(headroom.lowRam||headroom.lowMemory||headroom.available<=headroom.threshold)return null
        val budget=minOf(FiniteArchiveMetadataReuse.BASE_FRAGMENT_BYTES,
            (headroom.available-headroom.threshold)/32,headroom.jvmHeadroom/16)
        if(size>budget)return null
        val candidate=known?:candidate(spec)?:return null
        if(candidate.segment==null&&size>64*1024)return null
        // Account both the temporary direct copy and the final cache copy.
        val reservation=SpeculativeMemoryAdmission.process.tryReserve(size*2,
            SpeculativeMemoryAdmission.limit(headroom))?:return null
        return try{Capture(candidate,ByteArray(size.toInt()),receivedAtMs+ttl,ticket,budget,reservation)}
        catch(error:Throwable){reservation.close();throw error}
    }
    fun decorate(factory:DataSource.Factory):DataSource.Factory=DataSource.Factory{
        val source=factory.createDataSource()
        object:DataSource by source{
            private var capture:Capture?=null
            override fun open(dataSpec:DataSpec):Long{
                capture?.close();capture=null
                val startedAtMs = now()
                val size=source.open(dataSpec)
                // A cache observer failure must not break ordinary playback.
                capture=runCatching{admit(source,dataSpec,size,startedAtMs)}.getOrNull()
                return size
            }
            override fun read(buffer:ByteArray,offset:Int,length:Int):Int{
                val count=try{source.read(buffer,offset,length)}catch(error:Exception){
                    capture?.close();capture=null;throw error
                }
                val current=capture
                if(current!=null&&count>0){
                    if(closed||playlist!==current.candidate.playlist||
                        count>current.bytes.size-current.used){
                        capture=null;current.close()
                    }else{
                        buffer.copyInto(current.bytes,current.used,offset,offset+count)
                        current.used+=count
                    }
                }
                return count
            }
            override fun close(){
                val current=capture;capture=null
                try{source.close()}catch(error:Throwable){current?.close();throw error}
                if(current!=null){
                    if(current.used!=current.bytes.size||closed){current.close();return}
                    try{worker.execute{
                        try{runCatching{publish(current)}}
                        finally{current.close()}
                    }}catch(_:java.util.concurrent.RejectedExecutionException){current.close()}
                }
            }
        }
    }
    private fun publish(c:Capture){
        val candidate=c.candidate
        if(closed||playlist!==candidate.playlist||scope.fragmentTicket()!=c.ticket)return
        val ttl=c.expires-now()
        if(ttl<=0)return
        val map=candidate.map
        val initKey=FiniteArchiveMetadataReuse.InitKey(map.uri,map.offset,map.length)
        val segment=candidate.segment
        if(segment==null){
            val proof=directProof(c.bytes) ?: return
            scope.rememberDirectInit(initKey,c.bytes,ttl,proof)
            return
        }
        val proof=scope.directInitProof(initKey,::directProof)?:return
        val initial=proof.report
        val report=CmafBoxInspector.inspect(c.bytes,initial)
        if(report.errors.isNotEmpty()||report.tracks.any{it.encrypted}||report.fragments.size!=1)return
        val fragment=report.fragments.single()
        if(fragment.trackId!=initial.tracks.single().trackId||
            fragment.timescale!=initial.tracks.single().timescale||
            fragment.sampleEncryptionBoxPresent||fragment.sampleAuxiliarySizesPresent||
            fragment.sampleAuxiliaryOffsetsPresent||fragment.sampleGroupDescriptionPresent||
            fragment.sampleToGroupPresent||fragment.sampleGroupEncryptionPresent||
            !fragment.timingComplete||
            fragment.sampleTimings.firstOrNull()?.sampleFlags?.let{it and 0x10000L==0L}!=true)return
        val key=FiniteArchiveMetadataReuse.FragmentKey(
            UriUtil.resolveToUri(candidate.playlist.baseUri,segment.url).toString(),
            segment.byteRangeOffset,segment.byteRangeLength,proof.digest,
            segment.relativeStartTimeUs,segment.durationUs,
            candidate.playlist.discontinuitySequence+segment.relativeDiscontinuitySequence)
        if(!closed&&playlist===candidate.playlist){
            scope.rememberFragment(key,c.bytes,c.expires-now(),c.budget,c.ticket)
            if(app.grandvisor.DiagnosticLogs.recording)android.util.Log.i("GrandVisorSingleDecoder",
                "ARCHIVE_DIRECT_SOURCE_OBSERVED bytes=${c.bytes.size} scope=FINITE_CLEAR")
        }
    }
    private fun directProof(bytes:ByteArray):FiniteArchiveMetadataReuse.DirectInitProof? {
        val report=CmafBoxInspector.inspect(bytes)
        if(!clearVideoInitialization(report))return null
        // The fragment inspector consumes track metadata and trex; avoid retaining any raw init NAL.
        val track=report.tracks.single()
        val config=requireNotNull(track.hevcConfiguration).copy(rawVpsNals=emptyList(),rawSpsNals=emptyList(),rawPpsNals=emptyList())
        val reusable=report.copy(tracks=listOf(track.copy(hevcConfiguration=config)))
        return FiniteArchiveMetadataReuse.DirectInitProof(reusable,ClearCompositionCertificates.digest(bytes))
    }
    private fun clearVideoInitialization(report:CmafBoxInspector.Report):Boolean{
        val track=report.tracks.singleOrNull()?:return false
        return report.errors.isEmpty()&&track.handler=="vide"&&track.hevcConfiguration!=null&&
            !track.encrypted&&track.protectionScheme==null&&track.trackEncryption==null&&
            !track.sampleEncryptionBoxPresent&&!track.sampleAuxiliarySizesPresent&&
            !track.sampleAuxiliaryOffsetsPresent&&!track.sampleGroupDescriptionPresent&&!track.sampleToGroupPresent
    }
    // Main-looper release must not join a worker building its playlist index.
    override fun close(){closed=true;playlist=null;index=null}

    companion object{
        private const val MAX_CAPTURE=4L*1024*1024
        private val worker=ThreadPoolExecutor(1,1,30L,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(2),
            {task->Thread({android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);task.run()},
                "PitwallDirectSourceProof").apply{isDaemon=true}},
            ThreadPoolExecutor.AbortPolicy()).apply{allowCoreThreadTimeOut(true)}

        /** Direct media requests do not have the capture factory's token
         * headers. Reject any response whose Vary depends on those headers,
         * cookies, uncontrolled compression, or a different range/redirect.
         * Native CORS selectors may be proved absent on the actual request. */
        fun directResponseFreshness(headers: Map<String, List<String>>, position: Long, length: Long, size: Long,
                                    responseDelayMs: Long = 0,
                                    boundRequestVariants: Set<String> = emptySet()): Long {
            fun header(name:String)=headers.entries.filter{it.key.equals(name,true)}.flatMap{it.value}
            if(size<=0||position<0||header("Content-Length").singleOrNull()?.toLongOrNull()!=size||
                header("Content-Encoding").any{!it.equals("identity",true)}||
                ArchiveResponseFreshness.varySelectors(header("Vary")).any {
                    it in setOf("ascendontoken", "entitlementtoken")
                })return 0L
            if(length==C.LENGTH_UNSET.toLong()){
                if(position!=0L||header("Content-Range").isNotEmpty())return 0L
            }else{
                if(length!=size||length<=0||position>Long.MAX_VALUE-length)return 0L
                val range=header("Content-Range").singleOrNull()?:return 0L
                val prefix="bytes $position-${position+length-1}/"
                if(!range.startsWith(prefix)||range.removePrefix(prefix).toLongOrNull()
                    ?.let{it>=position+length}!=true)return 0L
            }
            return ArchiveResponseFreshness.evaluate(headers, responseDelayMs = responseDelayMs,
                boundRequestVariants = boundRequestVariants).ttlMs
        }
    }
}
