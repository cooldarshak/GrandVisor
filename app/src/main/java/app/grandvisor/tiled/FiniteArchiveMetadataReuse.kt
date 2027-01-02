package app.grandvisor.tiled

import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import java.security.MessageDigest

/** Short-lived, authorization-scoped finite replay metadata and bounded clear
 * fragment copies, owned by the current AppState playback lifetime. No disk,
 * keys, licenses or protected payloads. Every reuse still requires full proof. */
internal class FiniteArchiveMetadataReuse(
    private val indexMode:()->IndexMode={
        if(MetadataIndexShadow.candidateEnabled)IndexMode.CANDIDATE
        else if(ArchiveSchedulerShadow.enabled&&app.grandvisor.DiagnosticLogs.recording)IndexMode.SHADOW else IndexMode.OFF
    },
    private val indexFactory:()->MetadataIndexShadow={MetadataIndexShadow()},
    private val memoryLedger:app.grandvisor.MediaMemoryAccounting=app.grandvisor.MediaMemoryAccounting.process,
    private val nativeContext:android.content.Context?=null,
    private val ordinaryIndexOwner:()->Any?={ null },
    private val replaySnapshots:Boolean=false,
    private val nowMs:()->Long={android.os.SystemClock.elapsedRealtime()}
){
    internal enum class IndexMode { OFF, SHADOW, CANDIDATE }
    // Parse-only keys cannot match URL-only lookups, even when both entries
    // belong to the same account, network and master playlist.
    data class PlaylistKey(val uri:String,val master:HlsMultivariantPlaylist?,
                           val verifiedBody:java.math.BigInteger? = null) {
        fun forBody(bytes:ByteArray) = copy(verifiedBody = java.math.BigInteger(1,
            MessageDigest.getInstance("SHA-256").digest(bytes)))
    }
    data class InitKey(val uri:String,val offset:Long,val length:Long)
    data class FragmentKey(val uri:String,val offset:Long,val length:Long,
                           val initDigest:String,val startUs:Long,val durationUs:Long,val discontinuity:Int) {
        fun body() = CameraBody(uri,offset,length,startUs,durationUs,discontinuity)
    }
    // A byte reservation only. Until the selected EXT-X-MAP has been
    // inspected there is no fragment key, cache entry or joinable flight.
    data class CameraBody(val uri:String,val offset:Long,val length:Long,
                          val startUs:Long,val durationUs:Long,val discontinuity:Int) {
        fun key(initDigest:String) = FragmentKey(uri,offset,length,initDigest,startUs,durationUs,discontinuity)
    }
    private data class PlaylistEntry(val value:HlsPlaylist,val expires:Long,val weight:Int,
                                     val raw:MetadataPayload? = null, val rawScope:Any? = null, var unusedWarmup:Boolean=false,
                                     val receipt: WarmReceipt? = null, var receiptReported: Boolean = false,
                                     val storedAtNs: Long = System.nanoTime())
    data class PlaylistHit(val value:HlsPlaylist,val raw:ByteArray?,val expiresAtMs:Long,val rawScope:Any?,
                           val storedAtNs:Long? = null)
    /** Opaque single-warm owner, independent of job completion. */
    class WarmReceipt internal constructor(internal val owner: FiniteArchiveMetadataReuse, internal val epoch: Long,
                                           internal val headerLimit: Int = 0) {
        companion object { private val ids=java.util.concurrent.atomic.AtomicLong() }
        internal val id=ids.incrementAndGet()
        @Volatile internal var masterRead = PickerMasterRead()
            private set
        @Volatile internal var variantRead = PickerMasterRead()
            private set
        @Volatile internal var initRead = PickerMasterRead()
            private set
        private val joined = java.util.concurrent.atomic.AtomicInteger()
        internal fun joinedRead() { joined.incrementAndGet() }
        fun joinedReads() = joined.get()
        // An in-progress init already has a checked master and variant.
        // Hand these parsed objects to that same foreground transaction,
        // never to another picker, HTTP client or programme loader.
        private val parents = mutableMapOf<PlaylistKey, PlaylistHit>()
        @Volatile private var closed = false
        @Synchronized internal fun stageParent(key: PlaylistKey, parsed: HlsPlaylist, until: Long, network: Any) {
            if (closed || !owner.replaySnapshots || !isCurrent() || key.verifiedBody != null ||
                parents.size >= 2 || until <= owner.nowMs() || owner.clearPlaylistWeight(parsed) == null) return
            if (parsed is HlsMultivariantPlaylist && key.master != null) return
            if (parsed is HlsMediaPlaylist && parsed.protectionSchemes != null) return
            parents[key] = PlaylistHit(parsed, null, until, network)
        }
        @Synchronized internal fun takeParent(key: PlaylistKey, network: Any): PlaylistHit? {
            if (closed || !isCurrent() || !(initRead.promoted || key.master == null && variantRead.promoted)) return null
            val hit = parents[key] ?: return null
            if (network != hit.rawScope || hit.expiresAtMs <= owner.nowMs()) return null
            return parents.remove(key)
        }
        @Synchronized internal fun retireReads() {
            closed = true
            parents.clear()
            masterRead.retire()
            variantRead.retire()
            initRead.retire()
            mediaLanes.forEach { it.retire() }
            mediaLanes.clear()
        }
        // The first source has published its parents and is reading video.
        // Reset only the single-use metadata handles. Never detach a reader
        // already adopted by Apply, or the independent media transfer.
        @Synchronized internal fun nextMetadataLane(): Boolean {
            if (closed || !isCurrent() || masterRead.promoted || variantRead.promoted || initRead.promoted) return false
            parents.clear()
            masterRead.retire()
            variantRead.retire()
            initRead.retire()
            masterRead = PickerMasterRead()
            variantRead = PickerMasterRead()
            initRead = PickerMasterRead()
            return true
        }
        @Synchronized internal fun promoteActive() = masterRead.promoteActive() ||
            variantRead.promoteActive() || initRead.promoteActive()
        // Apply may arrive while companion reads still overlap. Keep each
        // already-reserved source reachable by its exact identity until
        // delivery, without creating another read or holding a second body.
        private val mediaLanes = mutableListOf<PickerFragmentTransfer>()
        internal val media: PickerFragmentTransfer?
            @Synchronized get() = mediaLanes.lastOrNull()
        @Synchronized internal fun transferFor(source: PickerFragmentTransfer.Source, ticket: Long) =
            mediaLanes.lastOrNull { it.matches(source, ticket) }
        internal fun mediaCurrent(ticket: Long) = !closed && isCurrent() &&
            owner.mediaAllowed && owner.mediaEpoch == ticket

        @Synchronized internal fun beginMedia(source: PickerFragmentTransfer.Source, ticket: Long,
                                               untilMs: Long): PickerFragmentTransfer? {
            if (!mediaCurrent(ticket) || untilMs <= owner.nowMs()) return null
            mediaLanes.removeAll { it.drained() }
            if (mediaLanes.size >= 10 || mediaLanes.any { it.matches(source, ticket) }) return null
            return PickerFragmentTransfer(this, source, ticket, untilMs, owner.nowMs).also { mediaLanes.add(it) }
        }
        private val consumed = java.util.concurrent.atomic.AtomicInteger()
        private val consumedInit = java.util.concurrent.atomic.AtomicInteger()
        private val consumedMedia = java.util.concurrent.atomic.AtomicInteger()
        private val prepared = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var reusedResidentFragment = false
        internal val hasPreparedFragment get() = prepared.get() > 0 || reusedResidentFragment
        internal fun preparedFragments() = prepared.get()
        internal fun consumedPlaylist() { consumed.incrementAndGet() }
        internal fun consumedInitialization() { consumedInit.incrementAndGet() }
        internal fun consumedFragment() { consumedMedia.incrementAndGet() }
        internal fun preparedFragment() { prepared.incrementAndGet() }

        // Weak references cannot extend the lifetime of an evicted playlist.
        // This evidence never authorizes a read or changes cache recency.
        private class Prepared(val source: PickerFragmentTransfer.Source, val manifest: String,
                               master: HlsMultivariantPlaylist, media: HlsMediaPlaylist,
                               val init: InitKey, val completedNs: Long, val resident: Boolean = false) {
            val master = java.lang.ref.WeakReference(master)
            val media = java.lang.ref.WeakReference(media)
        }
        private val preparedSources = mutableMapOf<String, Prepared>()

        internal fun noteStored(source: PickerFragmentTransfer.Source, manifest: String,
                                master: HlsMultivariantPlaylist, media: HlsMediaPlaylist, init: InitKey) {
            synchronized(owner) {
                if (!closed && isCurrent()) preparedSources[source.label] =
                    Prepared(source, manifest, master, media, init, System.nanoTime())
            }
        }

        internal fun noteResident(source: PickerFragmentTransfer.Source, manifest: String,
                                  master: HlsMultivariantPlaylist, media: HlsMediaPlaylist, init: InitKey,
                                  maxBytes: Int): Boolean = synchronized(owner) {
            if (closed || !isCurrent() || !owner.mediaAllowed ||
                !Scope(owner, epoch, warmReceipt = this).prerequisitesResident(master, media, init, source.network))
                return@synchronized false
            val now = owner.nowMs()
            // Look up by exact stream, range, init digest, media clock and
            // discontinuity. Avoid even an LRU read on this advisory path.
            val hit = owner.fragments.entries.any { (key, entry) ->
                key == source.key && entry.warmReceipt == null && entry.networkScope == source.network &&
                    entry.expires > now && entry.bytes.size in 1..maxBytes
            }
            if (!hit) return@synchronized false
            preparedSources[source.label] = Prepared(source, manifest, master, media, init, System.nanoTime(), resident = true)
            reusedResidentFragment = true
            true
        }

        internal fun readyBefore(network: Any, handlerNs: Long, startUs: Long, durationUs: Long,
                                 requests: Map<String, Pair<String,Int>>): Boolean =
            pickerInputsBefore(network, handlerNs, startUs, durationUs, requests) != null

        internal fun pickerInputsBefore(network: Any, handlerNs: Long, startUs: Long, durationUs: Long,
                                         requests: Map<String, Pair<String,Int>>): Map<FragmentKey, Int>? = synchronized(owner) {
            if (closed || !isCurrent() || !owner.mediaAllowed || requests.isEmpty()) return null
            val scope = Scope(owner, epoch, warmReceipt = this)
            val now = owner.nowMs()
            val inputs = LinkedHashMap<FragmentKey, Int>(requests.size)
            for ((label, request) in requests) {
                val proof = preparedSources[label] ?: return null
                val source = proof.source
                val master = proof.master.get() ?: return null
                val media = proof.media.get() ?: return null
                if (proof.completedNs > handlerNs || proof.manifest != request.first || source.height != request.second ||
                    source.network != network || kotlin.math.abs(source.programmeStartUs - startUs) > 1_000L ||
                    kotlin.math.abs(source.key.durationUs - durationUs) > 1_000L ||
                    !scope.prerequisitesResident(master, media, proof.init, network)) return null
                val entry = owner.fragments.entries.firstOrNull { (key, item) ->
                    val ownsEntry = if (proof.resident) item.warmReceipt == null else item.warmReceipt === this
                    key == source.key && ownsEntry && item.networkScope == network &&
                        item.expires > now && item.storedAtNs <= handlerNs
                }?.value ?: return null
                if (inputs.put(source.key, entry.bytes.size) != null) return null
            }
            inputs
        }
        // Unlike the cumulative store counter this excludes entries lost
        // to pressure, expiry or network change before Apply.
        fun residentFragments(network: Any): Int = synchronized(owner) {
            if (!isCurrent() || !owner.mediaAllowed) return 0
            val now = owner.nowMs()
            val reused = preparedSources.values.filter { it.resident }.mapTo(hashSetOf()) { it.source.key }
            owner.fragments.count { (key, item) ->
                (item.warmReceipt === this || item.warmReceipt == null && key in reused) &&
                    item.networkScope == network && item.expires > now
            }
        }
        /** Count this receipt's validated resident prerequisites at Apply.
         * Staged parents and in-flight reads are intentionally excluded. */
        internal fun residentMetadata(network: Any): Pair<Int, Int> = synchronized(owner) {
            if (!isCurrent()) return 0 to 0
            val now = owner.nowMs()
            owner.playlists.values.count {
                it.receipt === this && it.rawScope == network && it.expires > now
            } to owner.inits.values.count {
                it.receipt === this && it.networkScope == network && it.expires > now
            }
        }
        fun consumedPlaylists(): Int = consumed.get()
        fun consumedInitializations():Int = consumedInit.get()
        fun consumedFragments():Int = consumedMedia.get()
        fun isCurrent():Boolean=owner.generation==epoch
    }
    // A cache transfer is not a verified composition. Only scalars travel
    // with the result, never the authority, URL or payload in diagnostics.
    // Detached usage token, no backing bytes, URI, or authority. A canceled
    // group cannot count as useful, and rereads count only once in usefulBytes.
    // One read can race both a direct subscriber and a cache lookup. They
    // share a scalar receipt, never a reference to the video or its session.
    // Foreground tokens are for provenance only. They must never reserve
    // cache space, extend retention or increase early-prefetch counters.
    class EarlyInput(val ticket: Long, val size: Int, val timingOnly: Boolean = false,
                     internal val a13Owner: Any? = null, internal val programmeStartUs: Long? = null) {
        internal var inspected = false
    }

    class FragmentUsage internal constructor(
        internal val ticket: Long, internal val size: Int, internal val prefetched: Boolean,
        internal val early: EarlyInput? = null, internal val direct: Boolean = false,
    ) {
        internal var used = false
    }
    data class FragmentHit(val bytes:ByteArray,val pickerId:Long?,val cacheEpoch:Long,
                           val usage:FragmentUsage)
    /** Epoch of privately held HTTP bodies. This does not assert a cache hit
     * or retain any cache owner. Apply can recheck it without a cache lock. */
    internal class AvcBodyEpoch(
        owner: FiniteArchiveMetadataReuse, private val epoch: Long, private val ticket: Long,
        private val network: Any, private val expiresAtMs: Long
    ) {
        private val cache = java.lang.ref.WeakReference(owner)
        private val version = owner.avcRetirements

        fun current(requestedNetwork: Any = network): Boolean {
            val owner = cache.get() ?: return false
            return network == requestedNetwork && owner.nowMs() < expiresAtMs && owner.mediaAllowed &&
                owner.generation == epoch && owner.mediaEpoch == ticket && owner.avcRetirements == version
        }

        fun matches(owner: FiniteArchiveMetadataReuse, generation: Long, media: Long,
                    requestNetwork: Any, retirements: Long): Boolean =
            cache.get() === owner && generation == epoch && media == ticket &&
                requestNetwork == network && retirements == version
    }

    /** Historical evidence only. Neither a read permit nor a reference
     * that can keep an evicted response, playlist or cache alive. */
    internal class AvcResidency internal constructor(
        owner: FiniteArchiveMetadataReuse, master: HlsMultivariantPlaylist, media: HlsMediaPlaylist,
        private val epoch: Long, private val ticket: Long, private val network: Any,
        private val version: Long, private val expiresAtMs: Long, val bytes: Int, val budget: Long
    ) {
        private val cache = java.lang.ref.WeakReference(owner)
        private val parent = java.lang.ref.WeakReference(master)
        private val variant = java.lang.ref.WeakReference(media)

        fun sameVariant(other: AvcResidency) = variant.get()?.baseUri == other.variant.get()?.baseUri

        internal fun independentOf(bodies: AvcBodyEpoch, variants: List<java.lang.ref.WeakReference<String>>): Boolean {
            val owner = cache.get() ?: return false
            val uri = variant.get()?.baseUri ?: return false
            return parent.get() != null && owner.nowMs() < expiresAtMs &&
                bodies.matches(owner, epoch, ticket, network, version) &&
                variants.all { it.get()?.let { incumbent -> incumbent != uri } == true }
        }

        fun sameSnapshot(other: AvcResidency): Boolean =
            cache.get()?.let { it === other.cache.get() } == true && epoch == other.epoch &&
                ticket == other.ticket && version == other.version

        fun current(url: String, requestedNetwork: Any): Boolean {
            val owner = cache.get() ?: return false
            return network == requestedNetwork && parent.get()?.baseUri == url && variant.get() != null &&
                owner.nowMs() < expiresAtMs && owner.mediaAllowed && owner.generation == epoch &&
                owner.mediaEpoch == ticket && owner.avcRetirements == version
        }
    }
    internal class AvcStore(val residency: AvcResidency?)

    data class DirectInitProof(val report:CmafBoxInspector.Report,val digest:String)
    private data class InitEntry(val bytes:MetadataPayload,val expires:Long,var unusedWarmup:Boolean=false,
                                 var directProof:DirectInitProof?=null,
                                 val receipt:WarmReceipt?=null,val networkScope:Any?=null,
                                 val scopedDigest:String?, var receiptReported:Boolean=false,
                                 val storedAtNs:Long = System.nanoTime())
    class InitHit internal constructor(val bytes:ByteArray, val storedAtNs:Long, private val confirm:((Any?)->Unit)?) {
        fun confirmValidated(currentNetworkScope:Any?) { confirm?.invoke(currentNetworkScope) }
    }
    private val playlists=LinkedHashMap<PlaylistKey,PlaylistEntry>(16,.75f,true)
    private val inits=LinkedHashMap<InitKey,InitEntry>(16,.75f,true)
    // Offscreen metadata has a separate, smaller-priority lifetime. It may
    // never evict programme/selected entries in the Rust-owned playback LRU.
    // Only validated finite parsed objects and clear init bytes, no raw HTTP
    // response, fragment, DRM material, player or offer is retained here.
    private val idleLists = linkedMapOf<PlaylistKey,PlaylistEntry>()
    private val idleInits = linkedMapOf<InitKey,InitEntry>()
    private val idleMemoryOwner = Any()
    private var idleExpiry = Long.MAX_VALUE
    private fun accountIdle() {
        idleExpiry = minOf(idleLists.values.minOfOrNull { it.expires } ?: Long.MAX_VALUE,
            idleInits.values.minOfOrNull { it.expires } ?: Long.MAX_VALUE)
        memoryLedger.record(idleMemoryOwner,app.grandvisor.MediaMemoryAccounting.Kind.ARCHIVE_CACHE,
            idleInits.values.sumOf { it.bytes.size.toLong() })
    }
    private fun pruneIdle(now:Long = Long.MAX_VALUE) {
        if (idleLists.isEmpty() && idleInits.isEmpty()) return
        idleLists.entries.removeAll { it.value.expires <= now }
        idleInits.entries.removeAll { (_, entry) ->
            if (entry.expires > now) false else { entry.bytes.retire(); true }
        }
        accountIdle()
    }
    private class FragmentEntry(val bytes:ByteArray,val expires:Long,
                                     val warmReceipt:WarmReceipt? = null,val networkScope:Any? = null, var optional:Boolean=false,
                                     var undoUntil:Long = 0L, val programme:Boolean = false,
                                     val usage: FragmentUsage, var cameraUntil:Long = 0L, val rolling:Boolean=false) {
        val storedAtNs = System.nanoTime()
        var copies = 0
        var retired = false
        fun reserved(now:Long) = undoUntil>now || cameraUntil>now || warmReceipt!=null
    }
    private val fragments=LinkedHashMap<FragmentKey,FragmentEntry>(8,.75f,true)
    // Diagnostics only. Record a bounded numeric history, never keep addresses,
    // credentials or bodies beyond eviction. Never use these IDs for a hit.
    private class CacheTrace(val id:Long, var reason:String?=null)
    private val removalHistory = LinkedHashMap<Long, CacheTrace>(128, 0.75f, true)
    private var removalSerial = 0L
    // A bounded negative proof only. No URL, bytes or grant is retained. A
    // collision can disqualify a cold trial but can never authorize a hit.
    private val priorBodies = linkedSetOf<Int>()
    private var historySaturated = false
    private var rollingStores=0L
    private var rollingHits=0L
    private var rewindKept = 0L
    private var rewindHits = 0L
    private fun historyKey(key:FragmentKey) = (key.hashCode().toLong() shl 32) xor key.startUs

    private fun cacheTrace(key:FragmentKey):CacheTrace {
        val fingerprint = historyKey(key)
        removalHistory[fingerprint]?.let { return it }
        if (removalHistory.size >= 128) removalHistory.remove(removalHistory.keys.first())
        return CacheTrace(traceIds.incrementAndGet()).also { removalHistory[fingerprint] = it }
    }

    // All retirements run under this cache's monitor. Even an unrelated
    // eviction invalidates the small picker snapshot. Apply never waits
    // behind a copy, invokes JNI or walks an access-order map.
    @Volatile private var avcRetirements = 0L
    private fun removed(key:FragmentKey, reason:String) {
        avcRetirements++
        if (!app.grandvisor.DiagnosticLogs.recording) return
        val trace = cacheTrace(key)
        trace.reason = reason
        if (removalSerial++ < 1024) android.util.Log.i("GrandVisorSingleDecoder",
            "CAMERA_CACHE_DISPOSITION epoch=$mediaEpoch cacheId=${trace.id} reason=$reason startUs=${key.startUs}")
    }

    private fun protectedProgramme(key:FragmentKey, entry:FragmentEntry, at:Long?):Boolean {
        if (!entry.programme || at==null || key.startUs<0 || key.durationUs<=0) return false
        val delta = key.startUs - at
        // Keep the programme through the parent following the imminent
        // one. When 454 was being composed in #28 the playhead was still
        // in 453. Evicting 455 here also starved the later 454 rewind.
        return delta / key.durationUs < 2 && delta > -10_000_000L - key.durationUs
    }
    /** One retained backing per eligible clear metadata payload. The
     * platform parser still consumes a bounded copy; the cache does not
     * retain another Java body when Rust admission succeeds. */
    private sealed interface MetadataPayload {
        val size:Int
        val nativeBacked:Boolean
        fun copyBytes():ByteArray
        fun retire()
    }
    private class HeapPayload(private val bytes:ByteArray):MetadataPayload {
        override val size get()=bytes.size
        override val nativeBacked=false
        override fun copyBytes()=bytes.copyOf()
        override fun retire(){bytes.fill(0)}
    }
    private class RustPayload(private val lease:NativeFragmentLease):MetadataPayload {
        override val size get()=lease.size
        override val nativeBacked=true
        override fun copyBytes()=lease.copyBytes()
        override fun retire(){lease.close()}
    }
    private fun storePayload(bytes:ByteArray):MetadataPayload {
        if(indexMode()==IndexMode.CANDIDATE&&mediaAllowed){
            val lease=try{nativeContext?.let { context->NativeFragmentLease.build(bytes.size,context){
                val started=app.grandvisor.PlanA2ActivationEvidence.boundaryStart()
                it.put(bytes)
                app.grandvisor.PlanA2ActivationEvidence.boundaryFinish(app.grandvisor.PlanA2ActivationEvidence.BoundaryOp.METADATA_DIRECT_WRITE,
                    started,true,bytes.size.toLong(),0L)
            } }}
                catch(_:RuntimeException){null}catch(_:LinkageError){null}
            if(lease!=null){count(Lookup.NATIVE_METADATA_PAYLOAD_STORED);return RustPayload(lease)}
            count(Lookup.NATIVE_METADATA_PAYLOAD_FALLBACK)
        }
        return HeapPayload(bytes.copyOf())
    }
    private fun copyPayload(payload:MetadataPayload):ByteArray {
        val start=if(payload.nativeBacked)app.grandvisor.PlanA2ActivationEvidence.boundaryStart() else 0L
        val result=payload.copyBytes()
        lookups.addAndGet(Lookup.METADATA_COPY_OUT_BYTES.ordinal,result.size.toLong())
        if(payload.nativeBacked){
            app.grandvisor.PlanA2ActivationEvidence.boundaryFinish(app.grandvisor.PlanA2ActivationEvidence.BoundaryOp.METADATA_DIRECT_READ,
                start,true,0L,result.size.toLong())
            count(Lookup.NATIVE_METADATA_PAYLOAD_READ)
        }
        return result
    }
    // Exact cache-owned bytes only; the parsed HLS graph and borrowed
    // caller copies are not estimated or double charged. Delta accounting
    // also enforces the admission limits without walking the cache again.
    private val metadataMemoryOwner=Any()
    private var playlistRawBytes=0L
    private var playlistWeight=0
    private var initBytes=0L
    private var heapMetadataBytes=0L
    private var nativeMetadataBytes=0L
    private fun chargePayload(payload:MetadataPayload,delta:Int){
        if(payload.nativeBacked)nativeMetadataBytes+=delta.toLong()*payload.size
        else heapMetadataBytes+=delta.toLong()*payload.size
        check(nativeMetadataBytes>=0&&heapMetadataBytes>=0)
    }
    @Synchronized fun payloadOwnership():Map<String,Long> = mapOf(
        "heapBytes" to heapMetadataBytes,"nativeLeaseBytes" to nativeMetadataBytes,
        "logicalBytes" to (playlistRawBytes+initBytes))
    private fun retirePayload(payload:MetadataPayload){
        chargePayload(payload,-1)
        try{payload.retire()}catch(_:RuntimeException){
            count(Lookup.NATIVE_METADATA_PAYLOAD_RETIRE_FAILED)
            android.util.Log.w("GrandVisorA3Memory","METADATA_PAYLOAD retirement=UNVERIFIED")
        }catch(_:LinkageError){
            count(Lookup.NATIVE_METADATA_PAYLOAD_RETIRE_FAILED)
            android.util.Log.w("GrandVisorA3Memory","METADATA_PAYLOAD retirement=UNVERIFIED")
        }
    }
    private fun accountMetadata(){
        memoryLedger.record(metadataMemoryOwner,app.grandvisor.MediaMemoryAccounting.Kind.ARCHIVE_CACHE,
            heapMetadataBytes) // native lease capacity is already charged by Rust fragment storage
        check(heapMetadataBytes+nativeMetadataBytes==playlistRawBytes+initBytes)
    }
    private fun retirePlaylist(entry:PlaylistEntry){
        avcRetirements++
        playlistRawBytes-=entry.raw?.size?:0
        playlistWeight-=entry.weight
        check(playlistRawBytes>=0&&playlistWeight>=0)
        entry.raw?.let(::retirePayload)
        if(entry.unusedWarmup)count(Lookup.WARMED_PLAYLIST_DISCARDED)
    }
    private fun retireInit(entry:InitEntry){
        avcRetirements++
        initBytes-=entry.bytes.size
        check(initBytes>=0)
        retirePayload(entry.bytes)
        if(entry.unusedWarmup)count(Lookup.WARMED_INIT_DISCARDED)
    }
    // A conservative lower bound: removal may leave an earlier stale value,
    // causing one extra scan, but insertion must always lower it. This avoids
    // walking both metadata maps on each lookup while no entry can expire.
    private var nextMetadataExpiry=Long.MAX_VALUE
    @Volatile private var indexShadow:MetadataIndexShadow?=null
    fun retireIndexObservation(){
        // Normal/default path has no observer and never takes this lock.
        if(indexShadow==null)return
        synchronized(this){
            // A new replay may have armed the index while the retiring viewer
            // waited for the diagnostic worker. Keep the new mode authoritative.
            if (indexMode() == IndexMode.OFF) {
                indexShadow?.close()
                indexShadow = null
            }
        }
    }
    // Diagnostics attach only to an empty cache. Ordinary playback can
    // inherit authorized metadata fetched before the viewer was mounted.
    private var importedOwner: Any? = null
    private fun adoptOrdinaryIndex() {
        if (indexShadow != null || playlists.isEmpty() && inits.isEmpty()) return
        val owner = ordinaryIndexOwner() ?: return
        if (owner === importedOwner || indexMode() != IndexMode.CANDIDATE) return
        importedOwner = owner
        val index = indexFactory()
        var installed = false
        try {
            if (!index.ownedMutations) return
            // Iterate in access order without calling get() or reading any
            // media bytes. Rust rebuilds its own membership and expiry state.
            var size = 0
            var earliest = Long.MAX_VALUE
            fun accepts(result: MetadataIndexShadow.Mutation?, expires: Long): Boolean {
                earliest = minOf(earliest, expires)
                size++
                return result != null && result.retired.isEmpty() &&
                    result.survivors == size && result.nextExpiry == earliest
            }
            for ((key, entry) in playlists) {
                if (!accepts(index.putOwned(1,key,entry.rawScope,entry.expires,entry.weight,entry.unusedWarmup),
                        entry.expires)) return
            }
            for ((key, entry) in inits) {
                if (!accepts(index.putOwned(2,key,entry.networkScope,entry.expires,entry.bytes.size,entry.unusedWarmup),
                        entry.expires)) return
            }
            if (owner !== ordinaryIndexOwner() || indexMode() != IndexMode.CANDIDATE) return
            nextMetadataExpiry = earliest
            indexShadow = index
            installed = true
        } finally {
            if (!installed) index.close()
        }
    }

    // No live membership reconstruction in manual or shadow comparisons.
    private fun indexObserver(mode:IndexMode=indexMode()):MetadataIndexShadow? {
        if(mode==IndexMode.OFF){
            indexShadow?.close();indexShadow=null;return null
        }
        if(indexShadow==null&&playlists.isEmpty()&&inits.isEmpty())indexShadow=indexFactory()
        return indexShadow
    }
    private val metadataAuthorityTrace = app.grandvisor.PlanA31OwnerTrace.Owner()
    private var mutationTicket = 0L
    private var lookupTicket = 0L

    /** Native mutation authority; Kotlin keeps only actual validated payload
     * ownership and checks exact retired payload identity and hard caps. */
    private fun ownedMutation(operation:(MetadataIndexShadow)->MetadataIndexShadow.Mutation?,
                              eligibleRetirement:(Any)->Boolean={true},requiredNextAfter:Long?=null):Boolean {
        if(indexMode()!=IndexMode.CANDIDATE)return false
        val index=indexObserver()?.takeIf{it.ownedMutations}?:return false
        val ticket = ++mutationTicket
        val result=operation(index)
        val retired=result?.retired.orEmpty()
        val lists=retired.filterIsInstance<PlaylistKey>()
        val init=retired.filterIsInstance<InitKey>()
        fun fail():Boolean{
            index.close();if(indexShadow===index)indexShadow=null
            count(Lookup.INDEX_MUTATION_FAILED)
            count(Lookup.INDEX_CANDIDATE_FALLBACK)
            metadataAuthorityTrace.decision("metadata.mutate", generation, ticket, true, false, false,
                true, "BOUND_CACHE", "NATIVE_REFUSED")
            return false
        }
        if(result==null||lists.size+init.size!=retired.size||lists.any{!playlists.containsKey(it)}||
            init.any{!inits.containsKey(it)}||retired.any{!eligibleRetirement(it)}||
            playlists.size+inits.size-retired.size!=result.survivors||
            requiredNextAfter!=null&&result.nextExpiry<=requiredNextAfter)return fail()
        val removedWeight=lists.sumOf{key->playlists.entries.first{it.key==key}.value.weight}
        // Iterate without access-order get() so a refused receipt cannot promote a victim.
        val removedInitBytes = init.sumOf { key -> inits.entries.first { it.key == key }.value.bytes.size.toLong() }
        if (playlists.size-lists.size > MetadataIndexShadow.MAX_PLAYLISTS || playlistWeight-removedWeight > MAX_PLAYLIST_WEIGHT ||
            inits.size-init.size > MAX_INIT_ENTRIES || initBytes-removedInitBytes > MAX_INIT_BYTES) return fail()
        if (requiredNextAfter != null) {
            repeat(lists.size) { count(Lookup.PLAYLIST_EXPIRED) }
            repeat(init.size) { count(Lookup.INIT_EXPIRED) }
        }
        lists.forEach{retirePlaylist(checkNotNull(playlists.remove(it)))}
        init.forEach{retireInit(checkNotNull(inits.remove(it)))}
        nextMetadataExpiry=result.nextExpiry
        accountMetadata()
        app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.METADATA_NATIVE_MUTATION_APPLIED)
        metadataAuthorityTrace.decision("metadata.mutate", generation, ticket, true, true, true,
            false, "BOUND_CACHE")
        return true
    }
    private fun unusedWarm(key:Any):Boolean=when(key){
        is PlaylistKey->playlists.entries.firstOrNull{it.key==key}?.value?.unusedWarmup==true
        is InitKey->inits.entries.firstOrNull{it.key==key}?.value?.unusedWarmup==true
        else->false
    }
    private fun expiredMetadata(key:Any,now:Long):Boolean=when(key){
        is PlaylistKey->playlists.entries.firstOrNull{it.key==key}?.value?.expires?.let{it<=now}==true
        is InitKey->inits.entries.firstOrNull{it.key==key}?.value?.expires?.let{it<=now}==true
        else->false
    }
    private enum class Lookup {
        PLAYLIST_HIT, PLAYLIST_MISS, PLAYLIST_RAW_COPY_SKIPPED, INIT_HIT, INIT_MISS,
        FRAGMENT_HIT, FRAGMENT_MISS, FRAGMENT_PRESSURE_DENIED, STALE_SCOPE,
        WARMED_PLAYLIST_STORED, WARMED_INIT_STORED, WARMED_PLAYLIST_USED, WARMED_INIT_USED, WARMED_PLAYLIST_DISCARDED, WARMED_INIT_DISCARDED,
        INDEX_CANDIDATE_HIT, INDEX_CANDIDATE_MISS, INDEX_CANDIDATE_FALLBACK,
        NATIVE_METADATA_PAYLOAD_STORED, NATIVE_METADATA_PAYLOAD_READ, NATIVE_METADATA_PAYLOAD_FALLBACK,
        NATIVE_METADATA_PAYLOAD_RETIRE_FAILED, PLAYLIST_STORE_NO_FRESHNESS,
        PARSE_BODY_STORED, PARSE_BODY_REUSED, PARSE_BODY_NATIVE_REUSED,
        PLAYLIST_CAPACITY_EVICTED, INIT_CAPACITY_EVICTED, PLAYLIST_EXPIRED, INIT_EXPIRED, PLAYLIST_RAW_CAPACITY_DENIED,
        INDEX_NO_OWNER, INDEX_COMMAND_FAILED, INDEX_PAYLOAD_MISMATCH, INDEX_MUTATION_FAILED,
        METADATA_COPY_OUT_BYTES, FRAGMENT_STORE_BYTES, FRAGMENT_COPY_OUT_BYTES,
        FRAGMENT_TRANSFER_BYTES, FRAGMENT_FOREGROUND_READ_BYTES
    }

    private val lookups = java.util.concurrent.atomic.AtomicLongArray(Lookup.entries.size)
    private val freshnessRefusals = java.util.concurrent.atomic.AtomicLongArray(ArchiveResponseFreshness.Outcome.entries.size)
    private fun count(metric: Lookup) {
        lookups.incrementAndGet(metric.ordinal)
        when(metric) {
            Lookup.INDEX_CANDIDATE_HIT -> app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.INDEX_CANDIDATE_HIT)
            Lookup.INDEX_CANDIDATE_MISS -> app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.INDEX_CANDIDATE_MISS)
            Lookup.INDEX_CANDIDATE_FALLBACK -> app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.INDEX_CANDIDATE_FALLBACK)
            Lookup.NATIVE_METADATA_PAYLOAD_READ -> app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.METADATA_NATIVE_PAYLOAD_READ)
            Lookup.NATIVE_METADATA_PAYLOAD_FALLBACK,Lookup.NATIVE_METADATA_PAYLOAD_RETIRE_FAILED ->
                app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.METADATA_PAYLOAD_FALLBACK)
            else -> Unit
        }
    }

    /** Actual finite response was not admitted because the response did not
     * authorize a positive freshness lifetime. Never turn this into a cache hit. */
    @Synchronized private fun notePlaylistStoreNoFreshness(epoch: Long, outcome: ArchiveResponseFreshness.Outcome) {
        if (generation != epoch) return
        count(Lookup.PLAYLIST_STORE_NO_FRESHNESS)
        freshnessRefusals.incrementAndGet(outcome.ordinal)
    }

    /** One primitive snapshot on the input path, no per-key maps or boxing. */
    fun lookupSnapshot(): LongArray {
        val n = lookups.length()
        return LongArray(n + freshnessRefusals.length()) { i ->
            if (i < n) lookups.get(i) else freshnessRefusals.get(i - n)
        }
    }

    /** Lifetime totals or a window starting at the supplied snapshot. */
    fun lookupTotals(baseline: LongArray? = null): Map<String, Long> = buildMap {
        for (metric in Lookup.entries) {
            val i = metric.ordinal
            put(metric.name, lookups.get(i) - (baseline?.get(i) ?: 0L))
        }
        for (reason in ArchiveResponseFreshness.Outcome.entries) {
            if (reason == ArchiveResponseFreshness.Outcome.FRESH) continue
            val i = reason.ordinal
            put(reason.counterName, freshnessRefusals.get(i) - (baseline?.get(lookups.length() + i) ?: 0L))
        }
    }

    /** Explicit diagnostic stale-input case. Preserve consumed/ordinary entries, media tickets and playback epochs. */
    @Synchronized fun discardUnusedPickerWarmups() {
        pruneIdle()
        if(ownedMutation({it.discardOwned()},::unusedWarm))return
        val lists=playlists.entries.iterator()
        while(lists.hasNext()){
            val entry=lists.next().value
            if(entry.unusedWarmup){retirePlaylist(entry);lists.remove()}
        }
        val initializations=inits.entries.iterator()
        while(initializations.hasNext()){
            val entry=initializations.next().value
            if(entry.unusedWarmup){
                retireInit(entry);initializations.remove()
            }
        }
        accountMetadata()
        indexObserver()?.discardWarm(playlists.keys,inits.keys)
    }

    private var fragmentBytes=0L
    private var retiringFragmentBytes=0L
    private var peakBytes=0L
    private var promotedBytes=0L
    private var promotedCount=0L
    private var deferredGroups=0L
    private var flights = ArchiveFragmentFlights()
    @Volatile private var mediaEpoch=0L
    @Volatile private var mediaAllowed=true
    private fun accountFragments(){
        memoryLedger.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,fragmentBytes+retiringFragmentBytes)
    }

    // A private copy can outlive eviction. Keep its immutable source charged
    // and unwiped until the final copy leaves, then erase outside the cache lock.
    private fun retireFragment(entry: FragmentEntry) {
        check(!entry.retired)
        entry.retired = true
        if (entry.copies == 0) entry.bytes.fill(0)
        else retiringFragmentBytes += entry.bytes.size
    }

    private fun releaseFragmentCopies(entries: List<FragmentEntry>) {
        val retired = synchronized(this) {
            entries.filter { --it.copies == 0 && it.retired }
        }
        if (retired.isEmpty()) return
        retired.forEach { it.bytes.fill(0) }
        synchronized(this) {
            retiringFragmentBytes -= retired.sumOf { it.bytes.size.toLong() }
            accountFragments()
        }
    }
    private var rollingOwner: Any? = null
    private var rollingBudget = 0L
    private var lastDemandBudget=0L
    private var capacityMissMs: Long? = null
    // Media3 may already hold 40 s of samples. Its download cursor is not
    // the camera or rewind cursor. Use only a recent player clock.
    private data class PlaybackCursor(val positionUs:Long,val observedAt:Long,val generation:Long,val media:Long,
                                      val advancing:Boolean)
    @Volatile private var playbackCursor: PlaybackCursor? = null
    private var distantReclaimed = 0L
    private fun cursor(now: Long): Long? = playbackCursor?.takeIf {
        it.generation == generation && it.media == mediaEpoch && it.advancing && it.positionUs >= 0 && now-it.observedAt in 0L..2_000L
    }?.positionUs
    private var undoHits = 0L
    private var playedReclaimed = 0L
    private var fullDeferrals = 0L
    private var storedBytes = 0L
    private var usefulBytes = 0L
    private var reusedBytes = 0L
    private var prefetchedStoredBytes = 0L
    private var prefetchedInspectedBytes = 0L
    private var earlyCacheBytes = 0L
    private var earlyFlightBytes = 0L
    private var distantBypassBytes = 0L
    private var deferredForecastBytes = 0L
    private var deferredByClock = 0L
    private var editAt:Long? = null
    private var wideTierAt:Long? = null
    private var wideTier = 0L
    private var distantBypassAt:Long? = null
    internal enum class WarmAdmission { ALLOW, FULL, DISTANT_PRESSURE, RETIRED }
    // A paused playhead remains a retention hint only. It cannot authorize a
    // request, renew a TTL or survive an epoch change. An advancing sample
    // goes stale sooner because the next cut moves with playback.
    private fun retentionCursor(now:Long):Long? = playbackCursor?.takeIf {
        it.generation == generation && it.media == mediaEpoch && it.positionUs>=0 && now-it.observedAt in 0L..(if (it.advancing) 8_000L else 30_000L)
    }?.positionUs
    // Only estimates are held here. Foreground reads can always take priority.
    private val pendingCameraBytes = mutableMapOf<CameraBody, Long>()

    // Caller owns the cache monitor. An optional transfer can finish after
    // another lane has claimed the last slot. Check both before opening it
    // and before storing its copy. This never gates a foreground request.
    private fun roomForLookahead(bytes: Long, cap: Long): Boolean =
        bytes <= cap - fragmentBytes - pendingCameraBytes.values.sum() &&
            fragments.size + pendingCameraBytes.size < entryLimit(cap)

    private val prebuiltCameraCut = PrebuiltCameraCut()

    private fun clearFragmentsLocked(){
        prebuiltCameraCut.clear()
        pendingCameraBytes.clear()
        rollingOwner = null
        rollingBudget = 0L
        lastDemandBudget=0L
        removalHistory.clear()
        priorBodies.clear()
        historySaturated=false
        rollingStores=0L
        rollingHits=0L
        removalSerial=0L
        rewindKept=0L
        rewindHits=0L
        storedBytes=0L
        usefulBytes=0L
        reusedBytes=0L
        prefetchedStoredBytes=0L
        prefetchedInspectedBytes=0L
        earlyCacheBytes=0L
        earlyFlightBytes=0L
        distantBypassBytes=0L
        deferredForecastBytes=0L
        deferredByClock=0L
        editAt=null
        wideTierAt=null
        wideTier=0L
        distantBypassAt=null
        capacityMissMs=null
        playbackCursor=null
        distantReclaimed=0
        undoHits=0L
        playedReclaimed=0L
        fullDeferrals=0L
        peakBytes=0L
        promotedBytes=0L
        promotedCount=0L
        deferredGroups=0L
        flights.clear()
        flights = ArchiveFragmentFlights()
        originRunway=ArchiveOriginRunway()
        mediaEpoch++
        fragments.values.forEach(::retireFragment)
        fragments.clear();fragmentBytes=0L;accountFragments()
    }
    @Volatile private var originRunway=ArchiveOriginRunway()
    private val programmeProofs = ArchiveProgrammeProofs()
    private var metadataFlights = ArchiveMetadataFlights()
    private var auth:ByteArray?=null
    @Volatile private var generation=0L
    private fun clearLocked(){
        pruneIdle()
        generation++
        programmeProofs.clear()
        metadataFlights.retire()
        metadataFlights = ArchiveMetadataFlights()
        importedOwner = null
        indexShadow?.close();indexShadow=null
        auth?.fill(0);auth=null
        playlists.values.forEach(::retirePlaylist);playlists.clear()
        inits.values.forEach(::retireInit);inits.clear()
        check(playlistRawBytes==0L&&playlistWeight==0&&initBytes==0L)
        accountMetadata()
        nextMetadataExpiry=Long.MAX_VALUE
        clearFragmentsLocked()
    }
    @Synchronized fun clear(){clearLocked()}
    /** Explicit retirement of optional native backing, outside the main
     * UI owner. The existing heap cache and authorization generation survive. */
    @Synchronized fun retireNativePayloads(){
        if(indexMode()!=IndexMode.CANDIDATE)retireNativeMetadataLocked()
    }
    private fun retireNativeMetadataLocked():Boolean{
        if(nativeMetadataBytes==0L)return false
        val lists=playlists.entries.iterator()
        var changed=false
        while(lists.hasNext()){
            val entry=lists.next().value
            if(entry.raw?.nativeBacked==true){retirePlaylist(entry);lists.remove();changed=true}
        }
        val initializations=inits.entries.iterator()
        while(initializations.hasNext()){
            val entry=initializations.next().value
            if(entry.bytes.nativeBacked){retireInit(entry);initializations.remove();changed=true}
        }
        if(changed){
            indexShadow?.close();indexShadow=null
            accountMetadata()
        }
        return changed
    }
    @Synchronized fun constrainMedia(constrained:Boolean){
        if(constrained==!mediaAllowed)return
        mediaAllowed=!constrained
        if (constrained) pruneIdle()
        if(constrained){
            clearFragmentsLocked()
            if(retireNativeMetadataLocked())count(Lookup.NATIVE_METADATA_PAYLOAD_FALLBACK)
        }
    }
    private fun scopeKey(userAgent:String,ascendon:String,entitlement:String):ByteArray{
        val digest=MessageDigest.getInstance("SHA-256")
        for(value in listOf(userAgent,ascendon,entitlement)){
            val bytes=value.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes);bytes.fill(0)
        }
        return digest.digest()
    }
    // A dispatch delayed by IO must never rotate a newer sign-in's store.
    @Synchronized fun activeScope(userAgent:String,ascendon:String,entitlement:String):Scope? {
        val key=scopeKey(userAgent,ascendon,entitlement)
        return try {
            if (auth?.contentEquals(key)==true) Scope(this,generation) else null
        } finally { key.fill(0) }
    }
    @Synchronized fun scope(userAgent:String,ascendon:String,entitlement:String):Scope{
        val key=scopeKey(userAgent,ascendon,entitlement)
        if(auth?.contentEquals(key)!=true){clearLocked();auth=key}else key.fill(0)
        return Scope(this,generation)
    }
    // First unavailable prerequisite per actual incoming lane, never an assumed miss.
    internal enum class Supply { MASTER, PLAYLIST, INIT, VIDEO, RESIDENT, UNKNOWN }

    class Scope internal constructor(private val owner:FiniteArchiveMetadataReuse,private val epoch:Long,
                                     private val warmReceipt: WarmReceipt? = null,
                                     private val expectedReceipt: WarmReceipt? = null,
                                     private val pickerArchiveAccess: PickerArchiveAccess? = null){
        internal val pickerReads get() = warmReceipt?.takeIf { it.isCurrent() }
        internal val selectedReads get() = expectedReceipt?.takeIf {
            it.isCurrent() && pickerArchiveAccess?.staging != true
        }
        internal val pickerMaster get() = warmReceipt?.takeIf { it.isCurrent() }?.masterRead
        // Only the signed-in playback owner opts in. A snapshot is never a
        // new offer or a source of authorization for a different network.
        fun snapshotsEnabled() = owner.replaySnapshots && warmReceipt == null
        /** A cache-only first pick can leave time to warm another selected
         * camera. Verify original residency without advancing LRU or claiming
         * that this warm receipt stored, consumed or owns the entries. */
        internal fun prerequisitesResident(master: HlsMultivariantPlaylist, media: HlsMediaPlaylist,
                                            init: InitKey, network: Any): Boolean = synchronized(owner) {
            if (!pickerSnapshotsEnabled() || epoch != owner.generation || !owner.mediaAllowed) return false
            val now = owner.nowMs()
            val active = owner.currentInitEntry(init) ?: return false
            if (active.expires <= now || active.networkScope != network) return false
            var parent = false
            var variant = false
            for ((key, entry) in owner.playlists.asSequence() + owner.idleLists.asSequence()) {
                if (key.verifiedBody != null || entry.rawScope != network || entry.expires <= now) continue
                if (key.master == null && entry.value === master) parent = true
                if (key.master === master && entry.value === media) variant = true
            }
            parent && variant
        }
        /** Exact advertised rung and all prerequisites for a shared compressed
         * camera. A later consumer reconstructs the same key under its own
         * scope. Never retain a URL, signed offer or payload in the result. */
        // A13 owns only its speculative copies. Demand can adopt an input
        // at any point, after which normal replay retention takes precedence.
        internal fun retainA13(token: Any, starts: Set<Long>): Long = synchronized(owner) {
            if (epoch != owner.generation) return@synchronized 0L
            if (starts.isNotEmpty()) {
                owner.rollingOwner = token
                val heap = Runtime.getRuntime()
                val free = heap.maxMemory() - heap.totalMemory() + heap.freeMemory()
                // Leave room for the programme, next atlas, and in-flight bodies.
                owner.rollingBudget = minOf(96L * 1024 * 1024,
                    (free + owner.fragmentBytes - 128L * 1024 * 1024).coerceAtLeast(0L) / 2)
            } else if (owner.rollingOwner === token) {
                owner.rollingOwner = null
                owner.rollingBudget = 0L
            }
            var bytes = 0L
            val entries = owner.fragments.entries.iterator()
            while (entries.hasNext()) {
                val (key, entry) = entries.next()
                val early = entry.usage.early ?: continue
                if (early.a13Owner !== token || !entry.optional || entry.programme || entry.usage.used || entry.copies > 0) continue
                if (early.programmeStartUs in starts && entry.expires > owner.nowMs()) {
                    bytes += entry.bytes.size
                } else {
                    entries.remove()
                    owner.removed(key, "A13_WINDOW")
                    owner.fragmentBytes -= entry.bytes.size
                    owner.retireFragment(entry)
                }
            }
            owner.accountFragments()
            bytes
        }

        internal data class CameraSupply(val height: Int, val state: Supply)
        internal fun preparedCamera(label: String, url: String, ceiling: Int, small: Boolean,
                                    network: Any, startUs: Long, durationUs: Long,
                                    beforeNs: Long, reserveMs: Long = 0L): CameraSupply? = synchronized(owner) {
            if (ceiling <= 0 || epoch != owner.generation || !snapshotsEnabled() || !owner.mediaAllowed)
                return null
            val now = owner.nowMs()
            val master = (owner.playlists.asSequence() + owner.idleLists.asSequence()).firstOrNull { (key, entry) ->
                key.master == null && key.verifiedBody == null && key.uri == url &&
                    entry.rawScope == network && entry.expires > now && entry.storedAtNs <= beforeNs
            }?.value?.value as? HlsMultivariantPlaylist ?: return null
            val offered = master.variants.mapNotNull { variant ->
                variant.format.takeIf { format ->
                    format.height in 1..ceiling && format.width > 0 &&
                        format.roleFlags and androidx.media3.common.C.ROLE_FLAG_TRICK_PLAY == 0 &&
                        androidx.media3.common.MimeTypes.containsCodecsCorrespondingToMimeType(
                            format.codecs, androidx.media3.common.MimeTypes.VIDEO_H265)
                }?.height
            }
            val height = if (small)
                app.grandvisor.CameraDemand.smallHeight(offered,0,ceiling) ?: ceiling else ceiling
            if (height !in offered) return null
            val state = inspectSupply(mapOf(label to (url to height)),network,beforeNs,startUs,durationUs,
                null,reserveMs)?.singleOrNull() ?: return null
            CameraSupply(height,state)
        }

        /** Read-only evidence on Apply. Do not issue a read, move an LRU entry, copy a
         * payload or use the later network outcome to infer a hit. The media lookup
         * uses exactly the URI, range, init digest and programme interval of a lane. */
        internal fun pickerSupply(requests: Map<String, Pair<String, Int>>, network: Any,
                                  beforeNs: Long, startUs: Long, durationUs: Long,
                                  promoted: WarmReceipt?): List<Supply>? =
            inspectSupply(requests,network,beforeNs,startUs,durationUs,promoted,0L)

        // Diagnostic eligibility only. The final report must still prove
        // actual reuse and an independent post-selection video transfer.
        internal fun metadataOnlyTrial(requests: Map<String, Pair<String, Int>>, network: Any,
                                       beforeNs: Long, startUs: Long, durationUs: Long): Boolean =
            inspectSupply(requests,network,beforeNs,startUs,durationUs,null,0L,requireVacant=true)
                ?.all { it == Supply.VIDEO } == true

        internal fun vacantForTrial(body: CameraBody): Boolean = synchronized(owner) {
            snapshotsEnabled() && epoch == owner.generation && owner.mediaAllowed &&
                bodyHistory(body) == "UNSEEN_IN_EPOCH" && body !in owner.pendingCameraBytes &&
                owner.fragments.keys.none { it.body() == body } && owner.flights.vacantForTrial(body)
        }

        private fun inspectSupply(requests: Map<String, Pair<String, Int>>, network: Any,
                                  beforeNs: Long, startUs: Long, durationUs: Long,
                                  promoted: WarmReceipt?, reserveMs: Long, requireVacant: Boolean = false): List<Supply>? = synchronized(owner) {
            if (requests.isEmpty() || epoch != owner.generation || !owner.mediaAllowed ||
                !snapshotsEnabled() || startUs <= 0 || durationUs <= 0) return null
            val now = owner.nowMs()
            fun playlist(uri: String, master: HlsMultivariantPlaylist?) =
                (owner.playlists.asSequence() + owner.idleLists.asSequence()).firstOrNull { (key, entry) ->
                    key.verifiedBody == null && key.uri == uri && key.master === master &&
                        entry.rawScope == network && entry.expires > now && entry.storedAtNs <= beforeNs
                }?.value?.value
            requests.values.map { (url, height) ->
                val master = playlist(url, null) as? HlsMultivariantPlaylist ?: return@map Supply.MASTER
                val variant = master.variants.asSequence().filter {
                    val format = it.format
                    format.height == height && format.width > 0 &&
                        format.roleFlags and androidx.media3.common.C.ROLE_FLAG_TRICK_PLAY == 0 &&
                        androidx.media3.common.MimeTypes.containsCodecsCorrespondingToMimeType(
                            format.codecs, androidx.media3.common.MimeTypes.VIDEO_H265)
                }.maxByOrNull { it.format.bitrate } ?: return@map Supply.UNKNOWN
                val media = playlist(variant.url.toString(), master) as? HlsMediaPlaylist
                    ?: return@map Supply.PLAYLIST
                if (!media.hasProgramDateTime || !media.hasEndTag || media.protectionSchemes != null)
                    return@map Supply.UNKNOWN
                val local = startUs - media.startTimeUs
                val found = media.segments.binarySearchBy(local + 1_000L) { it.relativeStartTimeUs }
                val segment = media.segments.getOrNull(if (found >= 0) found else -found - 2)
                    ?: return@map Supply.UNKNOWN
                if (kotlin.math.abs(segment.relativeStartTimeUs - local) > 1_000L ||
                    kotlin.math.abs(segment.durationUs - durationUs) > 1_000L || segment.hasGapTag ||
                    segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null)
                    return@map Supply.UNKNOWN
                val map = segment.initializationSegment ?: return@map Supply.UNKNOWN
                fun uri(path: String) = androidx.media3.common.util.UriUtil.resolve(media.baseUri, path)
                val init = owner.currentInitEntry(InitKey(uri(map.url), map.byteRangeOffset, map.byteRangeLength))
                    ?.takeIf { it.networkScope == network && it.expires > now && it.storedAtNs <= beforeNs }
                    ?: return@map Supply.INIT
                val digest = init.scopedDigest ?: return@map Supply.UNKNOWN
                val key = FragmentKey(uri(segment.url), segment.byteRangeOffset, segment.byteRangeLength,
                    digest, segment.relativeStartTimeUs, segment.durationUs,
                    media.discontinuitySequence + segment.relativeDiscontinuitySequence)
                if (requireVacant && !vacantForTrial(key.body())) return@map Supply.UNKNOWN
                val hit = owner.fragments.entries.firstOrNull { (candidate, entry) ->
                    key == candidate && entry.expires > now && entry.storedAtNs <= beforeNs &&
                        entry.networkScope == network && (entry.warmReceipt == null || entry.warmReceipt === promoted)
                }?.value ?: return@map Supply.VIDEO
                // Keep only verified optional inputs for an approaching event.
                // A pressure trim or demand can still evict them. This changes
                // eviction preference only, never HTTP freshness or byte caps.
                if (reserveMs > 0 && hit.optional && hit.usage.early?.timingOnly == false &&
                    hit.usage.ticket == owner.mediaEpoch && hit.warmReceipt == null && !hit.usage.used) {
                    val other = owner.fragments.values.filter {
                        it !== hit && it.optional && it.cameraUntil > now && it.usage.early != null
                    }
                    if (other.size < 4 && other.sumOf { it.bytes.size.toLong() } + hit.bytes.size <= 8L*1024*1024) {
                        val deadline = minOf(hit.expires, now + reserveMs.coerceAtMost(6_000L))
                        hit.cameraUntil = maxOf(hit.cameraUntil, deadline)
                    }
                }
                Supply.RESIDENT
            }
        }

        internal fun programmeVerified(request: ArchiveProgrammeProofs.Request, network: Any) = synchronized(owner) {
            snapshotsEnabled() && epoch == owner.generation && owner.programmeProofs.contains(request,network,owner.nowMs())
        }
        internal fun rememberProgramme(request: ArchiveProgrammeProofs.Request, network: Any, expires: Long,
                                       media: HlsMediaPlaylist) = synchronized(owner) {
            if (snapshotsEnabled() && epoch == owner.generation && media.protectionSchemes == null &&
                owner.clearPlaylistWeight(media) != null) {
                val now = owner.nowMs()
                owner.programmeProofs.remember(request,network,now,minOf(expires,now + REPLAY_METADATA_MS))
            }
        }
        internal fun metadataFlights() = synchronized(owner) {
            if (epoch == owner.generation && pickerArchiveAccess?.staging != true) owner.metadataFlights else null
        }
        fun pickerSnapshotsEnabled() = owner.replaySnapshots && warmReceipt != null
        // Preserve both the account epoch and the cache owner. This scope
        // never exposes private picker entries or transfers their ownership.
        internal fun replayForCamera(): Scope? =
            if (pickerSnapshotsEnabled() && warmReceipt?.isCurrent() == true) Scope(owner, epoch) else null
        fun pickerBudget() = synchronized(owner) { maxOf(owner.lastDemandBudget, owner.rollingBudget) }
        /** Retry storage of a paid, exact selected-camera response. The
         * existing replay tiers still account for native/OS and JVM headroom.
         * No reservation or platform sample is acquired under this lock. */
        internal fun selectedEarlyCameraBudget(key: FragmentKey, size: Int, budget: Long, ticket: Long,
                                               headroom: NativeStitchingDeviceBudget.Headroom): Long? =
            synchronized(owner) {
                with(owner) {
                    if (epoch != generation || ticket != mediaEpoch || !mediaAllowed || !replaySnapshots ||
                        pickerArchiveAccess?.staging == true || headroom.lowRam || headroom.lowMemory ||
                        headroom.threshold < 0L || headroom.available <= headroom.threshold ||
                        size !in 1..8 * 1024 * 1024 || key.body() !in pendingCameraBytes || key in fragments)
                        return@synchronized null
                    val resident = fragmentBytes + retiringFragmentBytes
                    if (resident + size <= budget && fragments.size < entryLimit(budget)) return@synchronized null
                    val limit = replayBudget(headroom.available - headroom.threshold, headroom.jvmHeadroom,
                        expansionAllowed = true, wide = true, retained = fragmentBytes, recentlyFull = true)
                    limit.takeIf { it > budget && resident + size <= it &&
                        fragments.size < entryLimit(it - retiringFragmentBytes) }
                }
            }
        fun retainedBytes() = synchronized(owner) {
            if (epoch==owner.generation && owner.mediaAllowed) owner.fragmentBytes else 0L
        }
        fun playbackPosition(positionUs: Long, advancing: Boolean = true) {
            // The UI clock must not wait for a large media copy or eviction.
            val media = owner.mediaEpoch
            if (epoch == owner.generation && owner.mediaAllowed && owner.replaySnapshots)
                owner.playbackCursor = PlaybackCursor(positionUs,owner.nowMs(),epoch,media,advancing)
        }

        // Claim a diagnostic object once, even if the provider declines
        // ranges. The same object must not subsequently qualify as cold.
        internal fun markProbe(key:CameraBody):Boolean = synchronized(owner) {
            if (epoch!=owner.generation || !owner.mediaAllowed || owner.historySaturated) return@synchronized false
            if (owner.priorBodies.size>=4096) {
                owner.historySaturated=true
                return@synchronized false
            }
            owner.priorBodies.add(key.hashCode())
        }
        internal fun bodyHistory(key:CameraBody):String = synchronized(owner) {
            when {
                epoch!=owner.generation || !owner.mediaAllowed -> "UNKNOWN"
                key.hashCode() in owner.priorBodies -> "REFETCH"
                owner.historySaturated -> "UNKNOWN"
                else -> "UNSEEN_IN_EPOCH"
            }
        }

        fun noteCameraEdit() = synchronized(owner) {
            if (epoch==owner.generation && owner.mediaAllowed && owner.replaySnapshots)
                owner.editAt=owner.nowMs()
        }

        // Preserve a just-funded wide tier briefly while a removal switches
        // to a smaller graph. A real edit under cache pressure can retain
        // that capacity through repeated narrow changes. Reapply all heap,
        // OS and expansion limits on each call. No new download is requested.
        fun sourceBudget(available:Long,heap:Long,expansionAllowed:Boolean,wide:Boolean):Long = synchronized(owner) {
            with(owner) {
                if (epoch!=generation || !mediaAllowed) return 0L
                val now=nowMs()
                val recent=capacityMissMs?.let { now-it in 0L..8_000L } == true
                val normal=replayBudget(available,heap,expansionAllowed,wide,fragmentBytes,recent)
                if (wide && replaySnapshots && normal>2*BASE_FRAGMENT_BYTES) {
                    wideTierAt=now
                    wideTier=normal
                } else if (!wide && replaySnapshots && expansionAllowed && recent &&
                    editAt?.let { now-it in 0L..8_000L }==true &&
                    (fragmentBytes>normal || distantBypassAt?.let { now-it in 0L..8_000L }==true)) {
                    // #29 dropped 65,498,969 resident bytes to a 32 MiB
                    // allowance mid-edit. A recent bypass can justify a
                    // higher tier even after that first shrink has occurred.
                    return replayBudget(available,heap,true,true,fragmentBytes,true)
                } else if (!wide && expansionAllowed && wideTierAt?.let { now-it in 0L..8_000L }==true &&
                    fragmentBytes>normal) {
                    return minOf(wideTier,replayBudget(available,heap,true,true,fragmentBytes,recent))
                }
                normal
            }
        }

        // Only foreground groups which passed source inspection count. The
        // token remains valid for an in-flight copy evicted under the same
        // ticket, and a reset retires all outstanding accounting.
        fun consumedSources(receipts:Array<FragmentUsage?>): Unit = synchronized(owner) {
            with(owner) {
                if (epoch!=generation || !mediaAllowed || pickerArchiveAccess?.staging == true) return
                for (usage in receipts) {
                    if (usage==null || usage.ticket!=mediaEpoch) continue
                    val early = usage.early?.takeUnless { it.timingOnly }
                    if (early != null && early.ticket == mediaEpoch && early.size == usage.size && !early.inspected) {
                        early.inspected = true
                        if (usage.direct) earlyFlightBytes += usage.size else earlyCacheBytes += usage.size
                        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                            "CAMERA_EARLY_INPUT result=INSPECTED origin=${if (usage.direct) "FLIGHT" else "CACHE"} bytes=${usage.size}")
                    }
                    // Joined bytes are never a cache hit, even when a copy
                    // of the same read was independently admitted to storage.
                    if (usage.direct) continue
                    reusedBytes+=usage.size
                    if (!usage.used) {
                        usefulBytes+=usage.size
                        if (usage.prefetched) prefetchedInspectedBytes+=usage.size
                        usage.used=true
                    }
                }
            }
        }

        fun previousPlaybackPositionUs():Long? = if (epoch==owner.generation)
            owner.retentionCursor(owner.nowMs()) else null

        fun recentlyFull():Boolean = synchronized(owner) {
            epoch == owner.generation && owner.mediaAllowed &&
                owner.capacityMissMs?.let { owner.nowMs()-it in 0L..8_000L } == true
        }

        // Protect just the removed inputs at the claim and the next parent.
        // No pin on the decoder, no duplicate arrays and no change to freshness.
        fun retainForUndo(keys:List<FragmentKey>, network:Any):Int = synchronized(owner) {
            with(owner) {
                if (epoch!=generation || !mediaAllowed || !replaySnapshots) return 0
                val now = nowMs()
                var retained = 0
                for (key in keys.take(16)) {
                    val entry = fragments.entries.firstOrNull { it.key==key }?.value ?: continue
                    if (entry.expires<=now || entry.warmReceipt!=null || entry.networkScope!=network) continue
                    entry.undoUntil=minOf(now+8_000L,entry.expires)
                    retained++
                }
                retained
            }
        }

        // Single-worker TV sweeps rotate through the entire roster.
        // The optional store is separate from active programme metadata.
        internal fun withRosterHeaders() = withIdleHeaders(tv = false)
        internal fun withIdleHeaders(tv:Boolean): Pair<Scope, WarmReceipt> {
            val receipt = WarmReceipt(owner, epoch, if (tv) 5 else 22)
            return Scope(owner, epoch, warmReceipt = receipt) to receipt
        }
        internal val headersOnly get() = (warmReceipt?.headerLimit ?: 0) > 0
        fun withWarmReceipt(): Pair<Scope, WarmReceipt> {
            val receipt = WarmReceipt(owner, epoch)
            return Scope(owner, epoch, warmReceipt = receipt) to receipt
        }
        internal fun expectingReceipt(receipt: WarmReceipt?, pickerAccess: PickerArchiveAccess? = null): Scope =
            Scope(owner, epoch, expectedReceipt = receipt?.takeIf { it.owner === owner && it.epoch == epoch },
                pickerArchiveAccess = pickerAccess)
        fun notePlaylistStoreNoFreshness(outcome: ArchiveResponseFreshness.Outcome) =
            owner.notePlaylistStoreNoFreshness(epoch, outcome)
        fun playlist(key:PlaylistKey,speculative:Boolean=false):HlsPlaylist?=owner.playlist(epoch,key,speculative)
        internal fun prioritizeMasters(uris:Set<String>, network:Any?) = owner.prioritizeMasters(epoch,uris,network)
        fun playlistHit(key:PlaylistKey,speculative:Boolean=false,networkScope:Any?=null,
                        requireNetworkScope:Boolean=false,includeRaw:Boolean=true):PlaylistHit?=
            owner.playlistHit(epoch,key,speculative,networkScope,requireNetworkScope,expectedReceipt,includeRaw)
        fun rememberPlaylist(key:PlaylistKey,playlist:HlsPlaylist,ttl:Long,warmup:Boolean=false,raw:ByteArray?=null,rawScope:Any?=null)=
            owner.rememberPlaylist(epoch,key,playlist,ttl,warmup,raw,rawScope,null,warmReceipt)
        fun rememberPlaylistUntil(key:PlaylistKey,playlist:HlsPlaylist,expiresAtMs:Long,warmup:Boolean,raw:ByteArray?,rawScope:Any?)=
            owner.rememberPlaylist(epoch,key,playlist,0,warmup,raw,rawScope,expiresAtMs,warmReceipt)
        // Share only a completed prerequisite from an accepted camera.
        // A variant must keep its exact parsed master. The consumer still
        // has to inspect the initialization and prove the selected media.
        internal fun publishSelectedPlaylist(key: PlaylistKey, playlist: HlsPlaylist,
                                              expiresAtMs: Long, raw: ByteArray?, network: Any): Boolean =
            synchronized(owner) {
                with(owner) {
                    val receipt = warmReceipt ?: return@synchronized false
                    if (epoch != generation || !replaySnapshots ||
                        !receipt.mediaCurrent(mediaEpoch) || receipt.headerLimit != 0 || key.verifiedBody != null ||
                        key.uri != playlist.baseUri || key.master != null && playlist !is HlsMediaPlaylist ||
                        playlist is HlsMediaPlaylist && playlist.protectionSchemes != null) return@synchronized false
                    val now = nowMs()
                    if (playlists.entries.any { it.key == key && it.value.rawScope == network && it.value.expires > now })
                        return@synchronized false
                    val deadline = key.master?.let { parent ->
                        val origin = (playlists.values.asSequence() + idleLists.values.asSequence()).firstOrNull {
                            it.value === parent && it.rawScope == network && it.expires > now
                        } ?: return@synchronized false
                        minOf(expiresAtMs,origin.expires)
                    } ?: expiresAtMs
                    rememberPlaylist(epoch,key,playlist,0L,true,raw,network,deadline,receipt)
                }
            }
        /** No HTTP freshness is inferred. Only a fresh full download can
         * address this parse, and its bytes must also match the retained body. */
        fun verifiedParse(key:PlaylistKey, bytes:ByteArray, network:Any):HlsPlaylist? =
            owner.verifiedParse(epoch,key,bytes,network)
        fun rememberParse(key:PlaylistKey, value:HlsPlaylist, bytes:ByteArray, network:Any):Boolean =
            !headersOnly && owner.rememberPlaylist(epoch,key,value,MAX_TTL,false,bytes,network,null,null,parseOnly=true)
        // A non-promoting hint for parallel media lookup. This cannot replace
        // the normal init read and full byte validation on the playback worker.
        fun scopedInitDigest(key:InitKey,network:Any):String? = synchronized(owner) {
            if (epoch != owner.generation || !owner.mediaAllowed || !snapshotsEnabled()) null
            else owner.currentInitEntry(key)?.takeIf {
                it.networkScope == network && it.expires > owner.nowMs()
            }?.scopedDigest
        }
        fun initialization(key:InitKey,speculative:Boolean=false):ByteArray?=
            owner.initialization(epoch,key,speculative)
        fun initializationHit(key:InitKey,speculative:Boolean=false,networkScope:Any?=null,
                              requireNetworkScope:Boolean=false,maxCopyBytes:Int=Int.MAX_VALUE):InitHit?=
            owner.initializationHit(epoch,key,speculative,networkScope,expectedReceipt,requireNetworkScope,maxCopyBytes)
        fun rememberInit(key:InitKey,bytes:ByteArray,ttl:Long,warmup:Boolean=false,networkScope:Any?=null)=
            owner.rememberInit(epoch,key,bytes,ttl,warmup,receipt=warmReceipt,networkScope=networkScope)
        fun rememberInitUntil(key:InitKey,bytes:ByteArray,expiresAtMs:Long,warmup:Boolean=false,networkScope:Any?=null)=
            owner.rememberInit(epoch,key,bytes,0,warmup,receipt=warmReceipt,networkScope=networkScope,expiresAtMs=expiresAtMs)
        fun directInitProof(key:InitKey, inspect:(ByteArray)->DirectInitProof?): DirectInitProof? =
            owner.directInitProof(epoch,key,inspect)
        fun rememberDirectInit(key:InitKey,bytes:ByteArray,ttl:Long,proof:DirectInitProof): Boolean =
            owner.rememberInit(epoch,key,bytes,ttl,false,proof)
        fun hasFragments(keys:List<FragmentKey>,budget:Long,network:Any?):Boolean =
            owner.hasFragments(epoch,keys,budget,expectedReceipt,network)
        fun hasCameraFragments(keys: List<FragmentKey>, budget: Long, network: Any?): Boolean =
            keys.isNotEmpty() && owner.cameraLanes(epoch, keys, budget, expectedReceipt, network,
                prioritize = false, exactNetwork = true).size == keys.size
        internal fun residentCameraInputs(keys: List<FragmentKey>, budget: Long, network: Any,
                                          beforeNs: Long): Map<FragmentKey, Int>? {
            val inputs = LinkedHashMap<FragmentKey, Int>(keys.size)
            owner.cameraLanes(epoch, keys, budget, expectedReceipt, network,
                prioritize = false, beforeNs = beforeNs, scopedMeasurements = inputs)
            return inputs.takeIf { it.isNotEmpty() && it.size == keys.size }
        }
        // Touch the whole requested group before the first worker can
        // shrink the LRU. This changes eviction order only. No bytes,
        // expiry extension, counters or consumption receipts are produced.
        fun prioritizeCamera(keys:List<FragmentKey>,budget:Long,network:Any?):Set<Int> =
            owner.cameraLanes(epoch,keys,budget,expectedReceipt,network,pickerArchiveAccess?.staging != true,
                exactNetwork = true)
        fun activeTransfers(): ArchiveFragmentFlights? = synchronized(owner) {
            owner.flights.takeIf { epoch == owner.generation && owner.mediaAllowed && pickerArchiveAccess?.staging != true }
        }
        internal fun beginPicker(source: PickerFragmentTransfer.Source, ticket: Long, untilMs: Long) =
            warmReceipt?.beginMedia(source, ticket, untilMs)
        internal fun pickerTransfer(source: PickerFragmentTransfer.Source, ticket: Long) =
            selectedReads?.transferFor(source, ticket)
        fun sourceStats() = synchronized(owner) {
            with(owner) {
                "cacheEpoch=$mediaEpoch residentBytes=$fragmentBytes peakBytes=$peakBytes residentEntries=${fragments.size} " +
                    "promotedBytes=$promotedBytes promotions=$promotedCount deferredGroups=$deferredGroups " +
                    "undoHits=$undoHits reclaimedPlayedBytes=$playedReclaimed fullDeferrals=$fullDeferrals " +
                    "distantReclaimedBytes=$distantReclaimed rewindProtected=$rewindKept rewindHits=$rewindHits " +
                    "storedBytes=$storedBytes usefulBytes=$usefulBytes reusedBytes=$reusedBytes " +
                    "earlyCacheBytes=$earlyCacheBytes earlyFlightBytes=$earlyFlightBytes " +
                    "prefetchedStoredBytes=$prefetchedStoredBytes prefetchedInspectedBytes=$prefetchedInspectedBytes " +
                    "distantBypassBytes=$distantBypassBytes clockDeferrals=$deferredByClock " +
                    "deferredForecastBytes=$deferredForecastBytes usageScope=INSPECTED_INPUTS"
            }
        }
        // Skip known duplicates and oversized ranges before issuing a picker
        // request. Unknown lengths still undergo exact admission on publication.
        /** Reserve against the same eligible victims used at publication. A
         * concurrent edit cannot count those bytes twice. Never evict on a
         * forecast or hold the cache monitor during a network read. */
        fun reserveEarly(key: FragmentKey, ticket: Long, network: Any, estimate: Long): AutoCloseable? =
            reserveCameraBody(key.body(), ticket, network, estimate, key)

        fun reserveCameraBody(body: CameraBody, ticket: Long, network: Any, estimate: Long,
                              exact: FragmentKey? = null, a13Owner: Any? = null): AutoCloseable? =
            synchronized(owner) {
                with(owner) {
                    if (epoch != generation || ticket != mediaEpoch || !mediaAllowed || estimate <= 0 ||
                        body in pendingCameraBytes || !replaySnapshots) return null
                    prune()
                    if (exact != null) {
                        if (exact.body() != body || exact in fragments) return null
                    } else if (fragments.keys.any { it.body() == body }) return null
                    if (a13Owner != null && a13Owner !== rollingOwner) return null
                    val base = lastDemandBudget.coerceIn(0L, MAX_FRAGMENT_BYTES)
                    val cap = if (a13Owner != null) maxOf(base, rollingBudget) else base
                    if (estimate > cap) return null
                    val now = nowMs()
                    val at = retentionCursor(now)
                    var free = cap - fragmentBytes - pendingCameraBytes.values.sum()
                    val limit = if (a13Owner != null && rollingBudget > 0 && cap >= BASE_FRAGMENT_BYTES)
                        96 else entryLimit(cap)
                    var slots = limit - fragments.size - pendingCameraBytes.size
                    for ((old, entry) in fragments) {
                        if (free >= estimate && slots > 0) break
                        if (a13Owner != null || !cameraVictim(old, entry, body, network, now, at)) continue
                        free += entry.bytes.size
                        slots++
                    }
                    if (free < estimate || slots <= 0) {
                        deferredGroups++
                        return null
                    }
                    claimCamera(body, ticket, estimate)
                }
            }

        // Called only under the owner monitor. The UI picker and composition
        // preparation share the same claims even when the UI wins the race.
        private fun claimCamera(key: CameraBody, ticket: Long, estimate: Long): AutoCloseable {
            owner.pendingCameraBytes[key] = estimate
            val closed = java.util.concurrent.atomic.AtomicBoolean()
            return AutoCloseable {
                if (closed.compareAndSet(false, true)) synchronized(owner) {
                    if (ticket == owner.mediaEpoch && epoch == owner.generation) owner.pendingCameraBytes.remove(key)
                }
            }
        }

        fun reservePicker(key: FragmentKey, ticket: Long, network: Any, limit: Long, estimate: Long): AutoCloseable? =
            synchronized(owner) {
                if (warmReceipt?.mediaCurrent(ticket) != true ||
                    !canPreparePicker(key, limit, network, estimate)) return null
                claimCamera(key.body(), ticket, estimate)
            }

        fun canPreparePicker(key: FragmentKey, limit: Long, network: Any? = null,
                             estimate: Long = key.length.takeIf { it > 0 } ?: limit): Boolean = synchronized(owner) {
            with(owner) {
                if (epoch != generation || !mediaAllowed || warmReceipt == null ||
                    estimate !in 1L..limit || key.length > limit || key.body() in pendingCameraBytes) return false
                prune()
                val cap = maxOf(lastDemandBudget, limit).coerceAtMost(MAX_FRAGMENT_BYTES)
                val now = nowMs()
                val at = retentionCursor(now)
                var free = cap - fragmentBytes - pendingCameraBytes.values.sum()
                var slots = entryLimit(cap) - fragments.size - pendingCameraBytes.size
                for ((old, entry) in fragments) {
                    if (old == key) {
                        // Never redownload a body already prepared by this
                        // receipt, or overwrite a demand or foreign network copy.
                        if (entry.warmReceipt == null || entry.warmReceipt === warmReceipt ||
                            network != null && entry.networkScope != network) return false
                    } else if (!cameraVictim(old, entry, key.body(), network, now, at)) continue
                    free += entry.bytes.size
                    slots++
                }
                val fits = free >= estimate && slots > 0
                if (!fits) deferredGroups++
                fits
            }
        }
        fun canWarmDistant(estimate:Long):Boolean =
            warmAdmission(estimate, -1L, 0L, 1f, spare=true)==WarmAdmission.ALLOW

        // "Next" to the download head can be several parents beyond playback.
        // The shared playhead remains available while a new scene is waiting
        // for its first per-session demand sample. Unknown clocks fail open
        // for the first neighbour. Foreground and committed seeks never enter.
        fun warmAdmission(estimate:Long, startUs:Long, durationUs:Long, speed:Float,
                          spare:Boolean):WarmAdmission = synchronized(owner) {
            with(owner) {
                if (epoch!=generation || !mediaAllowed) return WarmAdmission.RETIRED
                if (!replaySnapshots || lastDemandBudget<=0 || estimate<=0) return WarmAdmission.ALLOW
                val now=nowMs()
                val at=cursor(now)
                val distant=at!=null && durationUs>0 && startUs>at && speed.isFinite() && speed>0f &&
                    (startUs-at)/durationUs>=2 && startUs-at>=12_000_000.0*maxOf(1f,speed)
                if (!distant && !spare) return WarmAdmission.ALLOW
                prune()
                // A recent promoted read already had to bypass the cache.
                // Do not let a stale higher tier immediately authorize another
                // speculative group. Demand and committed seeks skip this gate.
                val fits=distantBypassAt?.let { now-it in 0L..2_000L }!=true &&
                    roomForLookahead(estimate, lastDemandBudget)
                if (!fits) {
                    deferredGroups++
                    fullDeferrals++
                    capacityMissMs=now
                    deferredForecastBytes+=estimate
                    if (distant) deferredByClock++
                    return if (distant) WarmAdmission.DISTANT_PRESSURE else WarmAdmission.FULL
                }
                WarmAdmission.ALLOW
            }
        }
        internal fun runway(ticket:Long):ArchiveOriginRunway? = synchronized(owner) {
            owner.originRunway.takeIf { owner.generation==epoch && owner.mediaEpoch==ticket && owner.mediaAllowed }
        }
        fun fragmentTicket():Long?=owner.fragmentTicket(epoch)
        internal fun prebuiltCut(): PrebuiltCameraCut? = synchronized(owner) {
            if (snapshotsEnabled() && fragmentTicket() != null) owner.prebuiltCameraCut else null
        }

        // Retry hint only. Identity changes bypass a prior miss, but do not
        // confer authority. prebuiltInputs still pins and rechecks every body.
        internal fun prebuiltOwners(keys: List<FragmentKey>, window: PrebuiltCameraCut.Window): List<Any>? =
            prebuiltLanes(keys, window)?.let { lanes -> lanes.map { it ?: return null } }

        internal fun prebuiltLanes(keys: List<FragmentKey>, window: PrebuiltCameraCut.Window): List<FragmentUsage?>? =
            synchronized(owner) {
                if (!snapshotsEnabled() || window.scope != fragmentTicket() ||
                    keys.size != window.incumbents) return@synchronized null
                val now = owner.nowMs()
                keys.map { key ->
                    owner.fragments.entries.firstOrNull { it.key == key }?.value?.takeIf {
                        it.expires > now && it.networkScope == window.network &&
                            !it.retired && it.warmReceipt == null
                    }?.usage
                }
            }

        // Take only already resident, independently inspected clear bytes.
        // This lookup does not extend leases or record a foreground cache hit.
        internal fun prebuiltInputs(keys: List<FragmentKey>, window: PrebuiltCameraCut.Window,
                                    maxBytes: Long = PrebuiltCameraCut.SOURCE_LIMIT.toLong()):
            List<PrebuiltCameraCut.Input>? {
            val entries = synchronized(owner) {
                if (window.scope != fragmentTicket() || !snapshotsEnabled() || keys.isEmpty()) return null
                val now = owner.nowMs()
                val entries = keys.map { key ->
                    owner.fragments.entries.firstOrNull { it.key == key }?.value?.takeIf {
                        it.expires > now && it.networkScope == window.network && it.warmReceipt == null
                    } ?: return null
                }
                if (entries.sumOf { it.bytes.size.toLong() } > minOf(maxBytes,PrebuiltCameraCut.SOURCE_LIMIT.toLong())) return null
                entries.onEach { it.copies++ }
            }
            val copies = mutableListOf<PrebuiltCameraCut.Input>()
            var handedOff = false
            try {
                entries.forEach { copies.add(PrebuiltCameraCut.Input(it.bytes.copyOf(), it.usage, it.expires)) }
                handedOff = synchronized(owner) {
                    val now = owner.nowMs()
                    window.scope == fragmentTicket() && snapshotsEnabled() &&
                        entries.all { !it.retired && it.expires > now }
                }
                return copies.takeIf { handedOff }
            } finally {
                if (!handedOff) copies.forEach { it.bytes.fill(0) }
                owner.releaseFragmentCopies(entries)
            }
        }

        internal fun avcBodyEpoch(network: Any, ticket: Long, expiresAtMs: Long): AvcBodyEpoch? =
            if (!snapshotsEnabled()) null else AvcBodyEpoch(owner, epoch, ticket, network, expiresAtMs)
                .takeIf { it.current() }
        fun fragment(key:FragmentKey,budget:Long=2*BASE_FRAGMENT_BYTES,networkScope:Any?=null):ByteArray?=
            fragmentHit(key,budget,networkScope)?.bytes
        fun fragmentHit(key:FragmentKey,budget:Long,networkScope:Any?,optional:Boolean=false,
                        rewindFromUs:Long?=null,requireNetworkScope:Boolean=false,
                        maxCopyBytes:Int=Int.MAX_VALUE):FragmentHit? =
            if (pickerArchiveAccess?.staging == true)
                owner.borrowPickerFragment(epoch, key, minOf(budget, maxCopyBytes.toLong()),
                    expectedReceipt, networkScope, pickerArchiveAccess)
            else owner.fragment(epoch,key,budget,expectedReceipt,networkScope,optional,rewindFromUs,
                requireNetworkScope,maxCopyBytes)
        fun rememberFragment(key:FragmentKey,bytes:ByteArray,ttl:Long,budget:Long,ticket:Long?=fragmentTicket())=
            owner.rememberFragment(epoch,key,bytes,ttl,budget,ticket)
        fun rememberReplayFragment(key:FragmentKey,bytes:ByteArray,ttl:Long,budget:Long,ticket:Long,
                                   network:Any,optional:Boolean,positionUs:Long?=null,programme:Boolean=false,
                                   expiresAtMs:Long=Long.MAX_VALUE,early:EarlyInput?=null):Boolean =
            snapshotsEnabled() && owner.rememberFragment(epoch,key,bytes,ttl,budget,ticket,
                networkScope=network,optional=optional,positionUs=positionUs,programme=programme,expiresAtMs=expiresAtMs,early=early)
        // Only the committed playback graph can attest to retirement. The
        // predicate must read volatile identities only, never acquire a lock.
        // It is checked at admission and never stored in the cache.
        fun rememberReplayFragment(key:FragmentKey,bytes:ByteArray,ttl:Long,budget:Long,ticket:Long,
                                   network:Any,optional:Boolean,positionUs:Long?=null,programme:Boolean=false,
                                   expiresAtMs:Long=Long.MAX_VALUE,early:EarlyInput?=null,
                                   committedMainOnly: () -> Boolean):Boolean =
            snapshotsEnabled() && owner.rememberFragment(epoch,key,bytes,ttl,budget,ticket,
                networkScope=network,optional=optional,positionUs=positionUs,programme=programme,
                expiresAtMs=expiresAtMs,early=early,
                committedMainOnly=committedMainOnly.takeIf { pickerArchiveAccess?.staging != true && expectedReceipt == null })
        // Capture the exact new holder and its parents in the store's
        // critical section. A missing or stale prerequisite loses evidence,
        // without changing normal retention or later demand validation.
        internal fun rememberAvcPicker(
            key: FragmentKey, bytes: ByteArray, expiresAtMs: Long, budget: Long, ticket: Long, network: Any,
            master: HlsMultivariantPlaylist?, media: HlsMediaPlaylist, initKey: InitKey, initDigest: String
        ): AvcStore? = synchronized(owner) {
            val now = owner.nowMs()
            if (expiresAtMs <= now || !rememberReplayFragment(key, bytes, expiresAtMs - now, budget,
                    ticket, network, optional = true, expiresAtMs = expiresAtMs)) return null
            val stored = AvcStore(null)
            if (master == null) return stored
            val parent = owner.playlists.entries.firstOrNull { (k, entry) ->
                k.master == null && k.verifiedBody == null && k.uri == master.baseUri &&
                    entry.value === master && entry.rawScope == network
            }?.value ?: return stored
            val variant = owner.playlists.entries.firstOrNull { (k, entry) ->
                k.master === master && k.verifiedBody == null && k.uri == media.baseUri &&
                    entry.value === media && entry.rawScope == network
            }?.value ?: return stored
            val init = owner.currentInitEntry(initKey)?.takeIf {
                it.networkScope == network && it.scopedDigest == initDigest
            } ?: return stored
            val fragment = owner.fragments.entries.firstOrNull { it.key == key }?.value ?: return stored
            if (fragment.networkScope != network || fragment.warmReceipt != null ||
                fragment.usage.ticket != ticket || fragment.bytes.size != bytes.size) return stored
            val expiry = minOf(parent.expires, variant.expires, init.expires, fragment.expires)
            if (expiry <= owner.nowMs()) return stored
            AvcStore(AvcResidency(owner, master, media, epoch, ticket, network, owner.avcRetirements,
                expiry, bytes.size, budget.coerceAtMost(MAX_FRAGMENT_BYTES)))
        }

        fun rememberPickerFragment(key:FragmentKey,bytes:ByteArray,ttl:Long,budget:Long,ticket:Long?,networkScope:Any):Boolean =
            warmReceipt?.let { owner.rememberFragment(epoch,key,bytes,ttl,budget,ticket,it,networkScope) } == true
        fun trimFragments() {
            if (pickerArchiveAccess?.staging != true) owner.trimFragments(epoch)
        }
    }
    /** The native index decides candidate membership before Kotlin looks up a
     * payload. The Kotlin map remains byte/metadata storage and applies exact
     * network, freshness and authorization checks after a native hit. Any
     * unavailable index falls back to the original Kotlin lookup. */
    private fun <T:Any> selectIndexed(kind:Int,key:Any,networkScope:Any?,required:Boolean,
                                    speculative:Boolean,prunedAt:Long,lookup:()->T?):T? {
        val mode=indexMode()
        val ticket = ++lookupTicket
        // Receipts describe membership only. A validated entry can still
        // expire before delivery, or be used solely for a speculative touch.
        fun receipt(outcome: String, invoked: Boolean, accepted: Boolean, reference: Boolean, reason: String = "NONE") {
            metadataAuthorityTrace.metadataLookup(generation, ticket, kind, outcome, invoked, accepted, reference, reason)
        }
        fun referenceLookup(): T? {
            app.grandvisor.PlanA2ActivationEvidence.record(app.grandvisor.PlanA2ActivationEvidence.Metric.INDEX_REFERENCE_LOOKUP)
            return lookup()
        }
        if(mode==IndexMode.OFF)return referenceLookup().also {
            receipt("REFERENCE", false, false, true, "PLATFORM_ROUTE")
        }
        val index=indexObserver(mode)
        if(mode==IndexMode.CANDIDATE){
            if(index==null){
                count(Lookup.INDEX_NO_OWNER)
                count(Lookup.INDEX_CANDIDATE_FALLBACK)
                return referenceLookup().also { receipt("REFERENCE", false, false, true, "NATIVE_UNAVAILABLE") }
            }
            val decision=index.lookup(kind,key,networkScope,required,speculative,false,
                playlists.keys,inits.keys,candidate=true,prunedAt=prunedAt)
            if(decision==null){
                count(Lookup.INDEX_COMMAND_FAILED)
                count(Lookup.INDEX_CANDIDATE_FALLBACK)
                val invoked = index.lastProbe != MetadataIndexShadow.Probe.NONE
                return referenceLookup().also {
                    receipt("REFERENCE", invoked, false, true, if (invoked) "NATIVE_REFUSED" else "NATIVE_UNAVAILABLE")
                }
            }
            if(!decision){
                count(Lookup.INDEX_CANDIDATE_MISS)
                receipt(if (index.lastProbe == MetadataIndexShadow.Probe.KNOWN) "KNOWN_MISS" else "COLD_MISS",
                    true, true, false)
                return null
            }
            val entry=lookup()
            if(entry==null){
                // The index admitted a hit without a matching Kotlin payload;
                // retire this generation and fail closed for this request.
                index.close();if(indexShadow===index)indexShadow=null
                count(Lookup.INDEX_PAYLOAD_MISMATCH)
                count(Lookup.INDEX_CANDIDATE_FALLBACK)
                receipt("PAYLOAD_MISMATCH", true, false, false, "PAYLOAD_MISMATCH")
                return null
            }
            count(Lookup.INDEX_CANDIDATE_HIT)
            receipt("HIT", true, true, false)
            return entry
        }
        val validated=referenceLookup()
        index?.lookup(kind,key,networkScope,required,speculative,
            validated!=null,playlists.keys,inits.keys,candidate=false,prunedAt=prunedAt)
        receipt("REFERENCE", index != null && index.lastProbe != MetadataIndexShadow.Probe.NONE,
            false, true, "SHADOW")
        return validated
    }
    // An evicted master orphans every variant keyed by its exact parse.
    // On a wide edit, give those small active roots priority over sidecars
    // before publishing the new graph. Touch the same index in both modes,
    // without claiming a cache hit, consuming a receipt or extending expiry.
    @Synchronized private fun prioritizeMasters(epoch:Long, uris:Set<String>, network:Any?):Set<String> {
        if (!replaySnapshots || epoch != generation || network == null || playlists.isEmpty()) return emptySet()
        val at = prune()
        val roots = playlists.entries.mapNotNull { (key,entry) ->
            key.takeIf { key.master == null && key.verifiedBody == null && key.uri in uris &&
                entry.value is HlsMultivariantPlaylist && entry.rawScope == network && entry.expires > at }
        }
        return roots.mapNotNullTo(mutableSetOf()) { key ->
            selectIndexed(1,key,network,true,true,at) { playlists[key] }?.let { key.uri }
        }
    }

    private fun playlist(epoch:Long,key:PlaylistKey,speculative:Boolean):HlsPlaylist?=
        playlistHit(epoch,key,speculative,null,false,null,includeRaw=false)?.value
    @Synchronized private fun verifiedParse(epoch:Long,key:PlaylistKey,bytes:ByteArray,network:Any):HlsPlaylist? {
        if (epoch != generation || key.verifiedBody == null || bytes.size !in 1..512*1024) return null
        val at = prune()
        val entry = selectIndexed(1,key,network,true,false,at) {
            playlists[key]?.takeIf { it.expires > at && it.rawScope == network }
        } ?: return null
        val payload = entry.raw ?: return null
        val retained = copyPayload(payload)
        try {
            if (!retained.contentEquals(bytes) || nowMs() >= entry.expires) return null
            count(Lookup.PARSE_BODY_REUSED)
            if (payload.nativeBacked) count(Lookup.PARSE_BODY_NATIVE_REUSED)
            return entry.value
        } finally { retained.fill(0) }
    }
    @Synchronized private fun playlistHit(epoch:Long,key:PlaylistKey,speculative:Boolean,networkScope:Any?,requireNetworkScope:Boolean,
                                          expectedReceipt:WarmReceipt?,includeRaw:Boolean):PlaylistHit?{
        if (key.verifiedBody != null) return null
        if (epoch != generation) {
            count(Lookup.STALE_SCOPE)
            return null
        }
        val prunedAt=prune()
        val entry=selectIndexed(1,key,networkScope,requireNetworkScope,speculative,prunedAt){
            playlists[key]?.takeIf { it.expires>prunedAt && (!requireNetworkScope || (networkScope != null && it.rawScope == networkScope)) }
        } ?: idleLists[key]?.takeIf { requireNetworkScope && networkScope != null &&
            it.rawScope == networkScope && it.expires > prunedAt }
        val raw = if (includeRaw) entry?.raw?.let(::copyPayload) else null
        if (entry == null || nowMs() >= entry.expires) {
            raw?.fill(0)
            count(Lookup.PLAYLIST_MISS)
            return null
        }
        count(Lookup.PLAYLIST_HIT)
        if (!speculative && entry.unusedWarmup) {
            entry.unusedWarmup=false;count(Lookup.WARMED_PLAYLIST_USED)
        }
        if (!speculative && !entry.receiptReported && expectedReceipt != null &&
            entry.receipt === expectedReceipt && requireNetworkScope && networkScope != null && entry.rawScope == networkScope) {
            entry.receiptReported = true
            expectedReceipt.consumedPlaylist()
        }
        if (!includeRaw && entry.raw != null) count(Lookup.PLAYLIST_RAW_COPY_SKIPPED)
        return PlaylistHit(entry.value,raw,entry.expires,entry.rawScope,entry.storedAtNs)
    }
    private fun initialization(epoch:Long,key:InitKey,speculative:Boolean):ByteArray? =
        initializationHit(epoch,key,speculative,null,null)?.bytes

    /** Must be called with cache ownership held. */
    private fun initLookup(epoch:Long,key:InitKey,speculative:Boolean,network:Any?=null,requireNetworkScope:Boolean=false):InitEntry? {
        if (epoch != generation) {
            count(Lookup.STALE_SCOPE)
            return null
        }
        val prunedAt=prune()
        // Match the payload scope in the index too. An ordinary network miss
        // must not promote an unrelated entry or invalidate the entire owner.
        val scoped = requireNetworkScope || (replaySnapshots && currentInitEntry(key)?.networkScope != null)
        val entry=selectIndexed(2,key,if (scoped) network else null,scoped,speculative,prunedAt){inits[key]?.takeIf{
            it.expires>prunedAt && (!scoped || (network != null && it.networkScope == network))
        }} ?: idleInits[key]?.takeIf { scoped && network != null &&
            it.networkScope == network && it.expires > prunedAt }
        if (entry == null) count(Lookup.INIT_MISS)
        return entry
    }

    // Only charge a use after the private copy (including JNI) finishes.
    private fun admitInit(entry:InitEntry,speculative:Boolean,copy:ByteArray?):Boolean {
        if (nowMs() >= entry.expires) {
            copy?.fill(0)
            count(Lookup.INIT_MISS)
            return false
        }
        count(Lookup.INIT_HIT)
        if (!speculative && entry.unusedWarmup) {
            entry.unusedWarmup=false
            count(Lookup.WARMED_INIT_USED)
        }
        return true
    }
    // Validation completion is not another cache lookup. Access-order
    // LinkedHashMap.get would silently refresh stale receipts or slow proof
    // jobs and diverge from the independent Rust index's observed LRU.
    private fun currentInitEntry(key:InitKey):InitEntry? =
        inits.entries.firstOrNull { it.key==key }?.value ?: idleInits[key]
    @Synchronized private fun initializationHit(epoch:Long,key:InitKey,speculative:Boolean,
            networkScope:Any?,expectedReceipt:WarmReceipt?,requireNetworkScope:Boolean=false,
            maxCopyBytes:Int=Int.MAX_VALUE):InitHit?{
        val entry=initLookup(epoch,key,speculative,networkScope,requireNetworkScope)?:return null
        // A known oversize init already fails the AVC window. Reject it
        // before allocating the private copy, without triggering an origin retry.
        check(entry.bytes.size <= maxCopyBytes) { "Archive init exceeds remaining window budget" }
        val copy=copyPayload(entry.bytes)
        if (!admitInit(entry,speculative,copy)) return null
        if(speculative || expectedReceipt==null || entry.receipt!==expectedReceipt ||
            networkScope==null || entry.networkScope!=networkScope || entry.receiptReported)
            return InitHit(copy,entry.storedAtNs,null)
        return InitHit(copy,entry.storedAtNs) { currentNetwork ->
            // A lookup is not actual preparation. Count only after the
            // caller validates the bytes from this exact cached entry.
            synchronized(this) {
                if(!speculative && expectedReceipt!=null && entry.receipt===expectedReceipt &&
                    epoch==generation && currentInitEntry(key)===entry && entry.expires>nowMs() &&
                    !entry.receiptReported && networkScope!=null && networkScope==currentNetwork &&
                    entry.networkScope==networkScope) {
                    if (requireNetworkScope) {
                        // The worker validated a mutable, private copy. Credit
                        // only the complete bytes of this exact resident holder.
                        val retained = copyPayload(entry.bytes)
                        try {
                            if (!retained.contentEquals(copy) || nowMs() >= entry.expires) return@synchronized
                        } finally { retained.fill(0) }
                    }
                    entry.receiptReported=true
                    expectedReceipt.consumedInitialization()
                }
            }
        }
    }
    /** Only the immutable parse of the current, unexpired entry may be reused. */
    private fun directInitProof(epoch:Long,key:InitKey,inspect:(ByteArray)->DirectInitProof?): DirectInitProof? {
        val entry:InitEntry
        val copy:ByteArray
        synchronized(this) {
            if(epoch!=generation)return null
            entry=initLookup(epoch,key,false)?:return null
            entry.directProof?.let { return if (admitInit(entry,false,null)) it else null }
            copy=copyPayload(entry.bytes)
            if (!admitInit(entry,false,copy)) return null
        }
        val parsed=try { inspect(copy) } finally { copy.fill(0) }
        return synchronized(this) {
            if(parsed==null || epoch!=generation || currentInitEntry(key)!==entry || entry.expires<=nowMs())null
            else {entry.directProof=parsed;parsed}
        }
    }
    @Synchronized private fun fragmentTicket(epoch:Long):Long?=
        mediaEpoch.takeIf{epoch==generation&&mediaAllowed}
    // Scheduling hint only. Do not consume a picker receipt, touch LRU order,
    // copy bytes or count hits. The normal read checks every condition again.
    private fun hasFragments(epoch:Long,keys:List<FragmentKey>,budget:Long,
                             expected:WarmReceipt?,network:Any?):Boolean =
        keys.isNotEmpty() && cameraLanes(epoch,keys,budget,expected,network,false).size==keys.size

    @Synchronized private fun cameraLanes(epoch:Long, keys:List<FragmentKey>, budget:Long,
            expected:WarmReceipt?, network:Any?, prioritize:Boolean, beforeNs:Long? = null,
            scopedMeasurements: MutableMap<FragmentKey, Int>? = null,
            exactNetwork: Boolean = scopedMeasurements != null):Set<Int> {
        if (epoch!=generation || !mediaAllowed || keys.isEmpty() || budget<=0 || exactNetwork && network == null)
            return emptySet()
        val now=nowMs()
        val lanes=mutableSetOf<Int>()
        var room=budget.coerceAtMost(MAX_FRAGMENT_BYTES)
        for ((i,key) in keys.withIndex()) {
            val entry=fragments.entries.firstOrNull { it.key==key }?.value ?: continue
            if (entry.expires<=now || entry.bytes.size>room || beforeNs != null && entry.storedAtNs > beforeNs ||
                exactNetwork && entry.networkScope != network ||
                entry.networkScope!=null && entry.networkScope!=network ||
                entry.warmReceipt!=null && (entry.warmReceipt!==expected || entry.networkScope!=network)) continue
            room-=entry.bytes.size
            scopedMeasurements?.put(key, entry.bytes.size)
            lanes+=i
        }
        if (prioritize) lanes.forEach { lane ->
            fragments[keys[lane]]?.let { entry ->
                // The other workers may promote or download a large source
                // before this one opens. Reserve only exact validated lanes.
                entry.cameraUntil=minOf(now+2_500L,entry.expires)
            }
        }
        return lanes
    }

    /** Borrow a bounded private copy for speculative composition. Keep the
     * original available for the same picker receipt and foreground fallback. */
    @Synchronized private fun borrowPickerFragment(epoch: Long, key: FragmentKey, limit: Long,
                                                   receipt: WarmReceipt?, network: Any?,
                                                   access: PickerArchiveAccess): FragmentHit? {
        if (epoch != generation || receipt?.mediaCurrent(mediaEpoch) != true || network == null || limit <= 0) return null
        val entry = fragments.entries.firstOrNull { it.key == key }?.value ?: return null
        if (entry.expires <= nowMs() || entry.bytes.size > limit || entry.networkScope != network ||
            entry.warmReceipt != null && entry.warmReceipt !== receipt ||
            !access.borrow(key, entry.bytes.size)) return null
        val bytes = entry.bytes.copyOf()
        if (entry.expires <= nowMs()) {
            bytes.fill(0)
            return null
        }
        // Preview work must not mark the original source bytes useful.
        return FragmentHit(bytes, null, epoch, FragmentUsage(mediaEpoch, bytes.size, false))
    }

    private fun fragment(epoch:Long,key:FragmentKey,budget:Long,expected:WarmReceipt?,networkScope:Any?,optional:Boolean,rewindFromUs:Long?,
                                        requireNetworkScope:Boolean,maxCopyBytes:Int):FragmentHit?{
        val cap=budget.coerceIn(0L,MAX_FRAGMENT_BYTES)
        val candidate=synchronized(this){
            if (epoch != generation) {
                count(Lookup.STALE_SCOPE)
                return null
            }
            if (!mediaAllowed) {
                count(Lookup.FRAGMENT_PRESSURE_DENIED)
                return null
            }
            prune()
            if (expected == null && !optional) lastDemandBudget=cap
            // An optional reader's cap limits its private copy. Only demand can
            // resize the shared foreground cache by selecting a smaller tier.
            val retainedCap = if (cap > 0) maxOf(cap, rollingBudget) else cap
            if(!optional && fragmentBytes>retainedCap){
                // Demand often asks for the oldest prefetched group first. Protect
                // the authorized hit in access order before enforcing a lower cap.
                val candidate = fragments.entries.firstOrNull { it.key == key }?.value
                if (candidate != null && candidate.bytes.size <= cap &&
                    (candidate.networkScope == null || candidate.networkScope == networkScope) &&
                    (candidate.warmReceipt == null || candidate.warmReceipt === expected)) fragments[key]
                // Trim background data before foreground and checked-picker
                // entries when a smaller graph requests a lower cache tier.
                evictOptional(retainedCap, Int.MAX_VALUE, key)
                evictDemand(retainedCap, Int.MAX_VALUE, key)
                accountFragments()
            }
            val resident = fragments[key]
            // Never allocate a private copy larger than the worker reservation.
            val eligible = resident?.takeIf {
                it.bytes.size <= maxCopyBytes && it.bytes.size <= cap &&
                    (!requireNetworkScope || it.networkScope != null) &&
                    (it.networkScope == null || it.networkScope == networkScope) &&
                    (it.warmReceipt == null || it.warmReceipt === expected)
            }
            if (eligible == null) {
                val reason=when {
                    resident==null -> removalHistory[historyKey(key)]?.reason ?: "NOT_RESIDENT"
                    resident.networkScope!=null && resident.networkScope!=networkScope -> "NETWORK"
                    resident.bytes.size > maxCopyBytes || resident.bytes.size > cap -> "COPY_BUDGET"
                    else -> "PICKER_RECEIPT"
                }
                logFragmentLookup(key,null,reason,optional,cap)
                return null
            }
            if (eligible.expires <= nowMs()) {
                expireFragment(key,eligible)
                logFragmentLookup(key,null,"EXPIRED",optional,cap)
                return null
            }
            if (eligible.warmReceipt != null) {
                logFragmentLookup(key,eligible,"HIT",optional,cap)
                return deliverFragment(epoch,key,eligible,optional,rewindFromUs,eligible.bytes)
            }
            eligible.copies++
            eligible
        }
        var output: ByteArray? = null
        var delivered=false
        try {
            val copy=candidate.bytes.copyOf().also { output=it }
            return synchronized(this) {
                if (epoch != generation || candidate.retired || !mediaAllowed) {
                    logFragmentLookup(key,null,"RETIRED_DURING_COPY",optional,cap)
                    null
                } else if (candidate.expires <= nowMs()) {
                    expireFragment(key,candidate)
                    logFragmentLookup(key,null,"EXPIRED",optional,cap)
                    null
                } else {
                    logFragmentLookup(key,candidate,"HIT",optional,cap)
                    deliverFragment(epoch,key,candidate,optional,rewindFromUs,copy).also { delivered=true }
                }
            }
        } finally {
            if (!delivered) output?.fill(0)
            releaseFragmentCopies(listOf(candidate))
        }
    }

    private fun expireFragment(key: FragmentKey, entry: FragmentEntry) {
        fragments.remove(key)
        removed(key,"EXPIRED")
        fragmentBytes-=entry.bytes.size
        retireFragment(entry)
        accountFragments()
    }

    private fun logFragmentLookup(key: FragmentKey, entry: FragmentEntry?, reason: String, optional: Boolean, cap: Long) {
        count(if (entry == null) Lookup.FRAGMENT_MISS else Lookup.FRAGMENT_HIT)
        if (app.grandvisor.DiagnosticLogs.recording && removalSerial++ < 1024) {
            val trace = cacheTrace(key)
            android.util.Log.i("GrandVisorSingleDecoder",
                "CAMERA_CACHE_LOOKUP epoch=$mediaEpoch cacheId=${trace.id} reason=$reason startUs=${key.startUs} " +
                    "optional=$optional cap=$cap programme=${entry?.programme} rolling=${entry?.rolling} rollingHits=$rollingHits")
        }
    }

    private fun deliverFragment(epoch: Long, key: FragmentKey, entry: FragmentEntry, optional: Boolean,
                                rewindFromUs: Long?, output: ByteArray): FragmentHit {
        if (entry.rolling && !optional) rollingHits++
        if (!optional && entry.programme) {
            val now = rewindFromUs ?: cursor(nowMs())
            if (now != null && key.startUs < now - key.durationUs && protectedProgramme(key,entry,now)) rewindHits++
        }
        if (!optional)
            lookups.addAndGet(Lookup.FRAGMENT_FOREGROUND_READ_BYTES.ordinal,entry.bytes.size.toLong())
        if(entry.warmReceipt != null){
            lookups.addAndGet(Lookup.FRAGMENT_TRANSFER_BYTES.ordinal,entry.bytes.size.toLong())
            fragments.remove(key)
            removed(key,"PICKER_CONSUMED")
            fragmentBytes-=entry.bytes.size
            accountFragments()
            entry.warmReceipt.consumedFragment()
            return FragmentHit(entry.bytes,entry.warmReceipt.id,epoch,entry.usage)
        }
        // A lookahead read of another lookahead must not pin it as
        // foreground data once its group is behind the live playhead.
        if (!optional && entry.undoUntil > nowMs()) {
            undoHits++
            entry.undoUntil=0L
        }
        if (!optional && entry.optional == true) {
            promotedBytes+=entry.bytes.size
            promotedCount++
            entry.optional=false
        }
        lookups.addAndGet(Lookup.FRAGMENT_COPY_OUT_BYTES.ordinal,output.size.toLong())
        return FragmentHit(output,null,epoch,entry.usage)
    }
    // Run on the cleanup dispatcher. Do not invalidate a foreground transfer,
    // the current programme, a camera reservation or any protected rewind.
    @Synchronized internal fun withdrawUnusedOptional(): Long {
        pruneIdle()
        val now = nowMs()
        val at = retentionCursor(now)
        var dropped = 0L
        val iterator = fragments.entries.iterator()
        while (iterator.hasNext()) {
            val (key,entry) = iterator.next()
            if (!entry.optional || entry.usage.used || entry.reserved(now) || entry.programme ||
                protectedProgramme(key,entry,at) || at == null || key.startUs <= at) continue
            removed(key,"A6_WITHDRAWAL")
            iterator.remove()
            fragmentBytes -= entry.bytes.size
            dropped += entry.bytes.size
            retireFragment(entry)
        }
        if (dropped > 0L) accountFragments()
        return dropped
    }

    @Synchronized private fun trimFragments(epoch:Long){
        if(epoch==generation)clearFragmentsLocked()
    }
    private fun evictOptional(room:Long, slots:Int, keep:FragmentKey) {
        val iterator=fragments.entries.iterator()
        while ((fragmentBytes > room || fragments.size >= slots) && iterator.hasNext()) {
            val (key,entry)=iterator.next()
            if (key==keep || !entry.optional || entry.copies != 0 || entry.reserved(nowMs()) ||
                protectedProgramme(key,entry,retentionCursor(nowMs()))) continue
            removed(key,"OPTIONAL_EVICTED")
            fragmentBytes-=entry.bytes.size
            iterator.remove()
            retireFragment(entry)
        }
    }

    // Picker data can displace a duplicate of distant buffered media,
    // never a live reservation, another network, or current/rewind inputs.
    private fun pickerVictim(old:FragmentKey, entry:FragmentEntry, target:CameraBody, network:Any?, now:Long):Boolean {
        val at=cursor(now) ?: return false
        return network!=null && entry.networkScope==network && old.discontinuity==target.discontinuity &&
            old.durationUs>0 && old.startUs>target.startUs &&
            (old.startUs-at)/old.durationUs>=2L
    }

    private fun cameraVictim(old: FragmentKey, entry: FragmentEntry, target: CameraBody,
                             network: Any?, now: Long, at: Long?) =
        old.body() != target && entry.copies == 0 && !entry.reserved(now) && entry.networkScope == network &&
            old.discontinuity == target.discontinuity && !protectedProgramme(old, entry, at) &&
            (entry.optional || pickerVictim(old, entry, target, network, now))

    // Drop the undo preference before exceeding a hard byte or entry cap.
    private fun evictDemand(room:Long, slots:Int, keep:FragmentKey) {
        val now=nowMs()
        val at=retentionCursor(now)
        // First discard inputs behind a ten second rewind. Then recycle
        // duplicate, already downloaded future segments before near samples.
        // If even the near set cannot fit, enforce the original hard limits.
        for (pass in (if (at!=null) -3 else 0)..4) {
            if (fragmentBytes<=room && fragments.size<slots) return
            val it=fragments.entries.iterator()
            while ((fragmentBytes>room || fragments.size>=slots) && it.hasNext()) {
                val (key,entry)=it.next()
                if (entry.copies != 0 || (pass<4 && key==keep) || (pass<=1 && entry.reserved(now))) continue
                // A smaller tier may fit four programme groups but not five.
                // Drop the extra future parent before either rewind group,
                // the playing group, the imminent parent or an undo reservation.
                val reservedProgramme = pass <= 2 && protectedProgramme(key, entry, at)
                if (pass == 1) {
                    if (at == null || key.durationUs <= 0) continue
                    val leadUs = key.startUs - at
                    if (leadUs < key.durationUs || reservedProgramme && leadUs == key.durationUs) continue
                } else if (reservedProgramme) continue
                if (pass<0) {
                    if (entry.warmReceipt!=null || at==null || key.durationUs<=0) continue
                    val delta=key.startUs-at
                    when (pass) {
                        -3 -> if (delta > -10_000_000L-key.durationUs) continue
                        -2 -> if (delta/key.durationUs < 2L) continue
                        -1 -> if (delta > -key.durationUs ||
                            (delta <= -10_000_000L && delta + key.durationUs > -10_000_000L)) continue
                    }
                    if (pass==-2) distantReclaimed+=entry.bytes.size else playedReclaimed+=entry.bytes.size
                }
                removed(key,when(pass) {
                    -3 -> "BEHIND_REWIND"
                    -2 -> "DISTANT"
                    -1 -> "PLAYED"
                    else -> if (keep==key || room>=0 && slots==Int.MAX_VALUE) "TIER_SHRINK" else "CAPACITY"
                })
                fragmentBytes-=entry.bytes.size
                retireFragment(entry)
                it.remove()
            }
        }
    }

    @Synchronized private fun rememberFragment(epoch:Long,key:FragmentKey,bytes:ByteArray,ttl:Long,budget:Long,ticket:Long?,
                                                warmReceipt:WarmReceipt?=null,networkScope:Any?=null,optional:Boolean=false,
                                                positionUs:Long?=null,programme:Boolean=false,
                                                // Default arguments run before this synchronized method acquires the lock.
                                                receivedAt:Long=nowMs(),expiresAtMs:Long=Long.MAX_VALUE,
                                                early:EarlyInput?=null,
                                                committedMainOnly:(() -> Boolean)?=null):Boolean{
        fun reject(reason:String):Boolean {
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "CAMERA_STORE_DECLINED reason=$reason optional=$optional entries=${fragments.size} bytes=$fragmentBytes budget=$budget")
            return false
        }
        if(epoch!=generation||ticket!=mediaEpoch || early != null &&
            (early.ticket != ticket || early.size != bytes.size)) return reject("STALE")
        if(!mediaAllowed)return reject("PRESSURE")
        if(ttl<=0||bytes.isEmpty())return reject("EXPIRED_OR_EMPTY")
        if (networkScope!=null && replaySnapshots) {
            if (priorBodies.size < 4096) priorBodies.add(key.body().hashCode()) else historySaturated=true
        }
        var rolling=false
        val lifetime=ttl.coerceAtMost(when {
            warmReceipt != null -> 4_000L
            replaySnapshots && networkScope != null -> PLAYBACK_WINDOW_MS
            else -> MAX_TTL
        })
        val expires=minOf(expiresAtMs,receivedAt.coerceAtMost(Long.MAX_VALUE-lifetime)+lifetime)
        if(nowMs()>=expires)return reject("EXPIRED_WAITING")
        val normalCap = budget.coerceIn(0L, MAX_FRAGMENT_BYTES)
        val totalCap = if (normalCap > 0 && (early?.a13Owner != null || !optional))
            maxOf(normalCap, rollingBudget) else normalCap
        if(bytes.size.toLong()>totalCap||bytes.size>8*1024*1024)return reject("OVERSIZE")
        prune()
        val cap=(totalCap-retiringFragmentBytes).coerceAtLeast(0L)
        val slots = if (rollingBudget > 0 && cap >= BASE_FRAGMENT_BYTES) 96 else entryLimit(cap)
        if (bytes.size.toLong() > cap) return reject("COPY_RETIRING")
        if (warmReceipt != null || optional) {
            val prior=fragments[key]
            if(prior!=null && (optional || prior.warmReceipt==null))return reject("DUPLICATE")
            val earlyReservation = early != null && !early.timingOnly
            if (optional && !earlyReservation && warmReceipt == null && pendingCameraBytes.isNotEmpty() &&
                (key.body() in pendingCameraBytes || !roomForLookahead(bytes.size.toLong(), cap))) {
                return reject("CAMERA_RESERVED")
            }
            if ((warmReceipt != null || earlyReservation) && (fragmentBytes+bytes.size>cap || fragments.size>=slots)) {
                val now=nowMs()
                val at=retentionCursor(now)
                val victims=fragments.entries.filter { (old,entry) ->
                    cameraVictim(old,entry,key.body(),networkScope,now,at)
                }.sortedByDescending { it.key.startUs }.map { it.key to it.value.bytes.size }
                val needed=fragmentBytes-(prior?.bytes?.size?:0)+bytes.size-cap
                if (victims.sumOf { it.second.toLong() } >= needed &&
                    (prior!=null || fragments.size-victims.size<slots)) {
                    for ((old,_) in victims) {
                        if (fragmentBytes-(prior?.bytes?.size?:0)+bytes.size<=cap &&
                            (prior!=null || fragments.size<slots)) break
                        val victim=fragments.remove(old) ?: continue
                        removed(old,if (earlyReservation) "EARLY_RESERVATION" else "PICKER_RESERVATION")
                        if (!victim.optional) distantReclaimed+=victim.bytes.size
                        fragmentBytes-=victim.bytes.size
                        retireFragment(victim)
                    }
                    accountFragments()
                }
            }
            // Reclaim passed lookahead first. Near-term camera switches
            // also outrank speculative groups farther into the same timeline.
            // The foreground and picker reservations are never victims.
            if (positionUs!=null && positionUs>=0 && optional &&
                (fragmentBytes+bytes.size>cap || fragments.size>=slots)) {
                val it=fragments.entries.iterator()
                while(it.hasNext() && (fragmentBytes+bytes.size>cap || fragments.size>=slots)){
                    val (old,value)=it.next()
                    if(value.copies != 0 || value.reserved(nowMs()) || value.networkScope!=networkScope ||
                        old.startUs>positionUs || old.durationUs>positionUs-old.startUs)continue
                    // Do not let a played foreground response occupy the entire
                    // rolling window. Keep ten seconds for rewind, and only age
                    // this rendition on a fresh clock in its own discontinuity.
                    if (protectedProgramme(old,value,positionUs)) continue
                    if (!value.optional) {
                        if (old.initDigest!=key.initDigest || old.discontinuity!=key.discontinuity ||
                            positionUs-old.startUs-old.durationUs<10_000_000L || key.startUs<positionUs) continue
                        playedReclaimed+=value.bytes.size
                    }
                    removed(old,"LOOKAHEAD_PLAYED")
                    fragmentBytes-=value.bytes.size
                    retireFragment(value)
                    it.remove()
                }
                if (key.startUs >= positionUs && (fragmentBytes+bytes.size>cap || fragments.size>=slots)) {
                    val distant = fragments.entries.filter { (old, value) ->
                        value.optional && value.copies == 0 && !value.reserved(nowMs()) && value.networkScope == networkScope &&
                            !protectedProgramme(old,value,positionUs) &&
                            old.discontinuity == key.discontinuity && old.startUs > key.startUs
                    }.sortedByDescending { it.key.startUs }
                    // Do not destroy a useful tail when the incoming data
                    // cannot fit even after all eligible victims are gone.
                    if (distant.sumOf { it.value.bytes.size.toLong() } >= fragmentBytes + bytes.size - cap &&
                        fragments.size - distant.size < slots) {
                        for ((old,value) in distant) {
                            if (fragmentBytes + bytes.size <= cap && fragments.size < slots) break
                            fragments.remove(old)
                            removed(old,"CLOSER_LOOKAHEAD")
                            fragmentBytes -= value.bytes.size
                            retireFragment(value)
                        }
                    }
                }
                accountFragments()
            }
            if(fragmentBytes-(prior?.bytes?.size?:0)+bytes.size>cap) {
                if (optional) capacityMissMs=nowMs()
                return reject("BYTE_LIMIT")
            }
            if(prior==null && fragments.size>=slots)return reject("ENTRY_LIMIT")
        }
        // A promoted download several segments ahead is still a *second*
        // copy. It already went to Media3. Never displace the playhead or
        // rewind window just to hold that copy, even on the demand lane.
        val now = nowMs()
        val at = retentionCursor(now)
        if (replaySnapshots && networkScope!=null && warmReceipt==null && !optional &&
            at!=null && key.durationUs>0 && key.startUs-at>=key.durationUs &&
            (fragmentBytes+bytes.size>cap || fragments.size>=slots) &&
            (programme || fragments.values.any { it.programme })) {
            // A programme successor may also replace an unreserved camera
            // copy. Do not bypass it solely because every other body is
            // nearer. An undo or active camera reservation still wins.
            val nextProgramme=programme && (key.startUs-at)/key.durationUs < 2L
            // A new layout often refetches the already buffered tail. Retain
            // one rolling window of *requested* inputs within the same cap.
            // Reclaim only completed old cameras or older distant copies.
            // Never compete with main rewind, the next two groups or a
            // selected camera. A hit cannot renew freshness or admission.
            val editing = editAt?.let { now-it in 0L..10_000L } == true &&
                key.startUs >= at && (key.startUs-at)/key.durationUs < 8L
            fun rotated(old: FragmentKey, value: FragmentEntry):Boolean {
                if (!editing || old.discontinuity!=key.discontinuity || value.networkScope!=networkScope ||
                    old.durationUs != key.durationUs || old.startUs>=key.startUs) return false
                val lead=old.startUs-at
                return !value.programme && lead <= -old.durationUs ||
                    lead/old.durationUs >= 2 && (programme || !value.programme) &&
                    (key.startUs-old.startUs)/old.durationUs >= 2
            }
            fun reclaimable(old: FragmentKey, value: FragmentEntry) =
                !value.reserved(now) && !protectedProgramme(old,value,at) &&
                    (rotated(old,value) || old.startUs>key.startUs || old.startUs-at <= -10_000_000L-old.durationUs ||
                        (nextProgramme && !value.programme && value.networkScope==networkScope &&
                            old.discontinuity==key.discontinuity))
            var free=cap-fragmentBytes
            var freeSlots=slots-fragments.size
            var priorSize = 0
            for ((old,value) in fragments) {
                // A borrowed backing stays charged even after retirement.
                // Never count it during preflight or evict others for a
                // same-key replacement which cannot be published.
                if (value.copies != 0) {
                    if (old==key) return reject("COPY_IN_PROGRESS")
                    continue
                }
                if (old==key || reclaimable(old,value)) {
                    if (old == key) priorSize = value.bytes.size
                    free+=value.bytes.size
                    freeSlots++
                }
            }
            // #195 group 425. After a committed switch back to the
            // programme, a 32 MiB tier still held ten retired camera
            // copies. Only on an otherwise unavoidable bypass, trade at
            // most four of those for one requested parent. Never borrow
            // programme, preview, in-flight, undo or selected capacity.
            var retiredCameras: Set<FragmentKey>? = null
            if ((free<bytes.size || freeSlots<1) && editing && programme && !nextProgramme &&
                committedMainOnly != null && cursor(now) == at && key !in fragments &&
                pendingCameraBytes.isEmpty() && committedMainOnly()) {
                val victims = fragments.entries.asSequence().filter { (old, value) ->
                    !value.programme && !value.optional && !value.reserved(now) && value.copies == 0 &&
                        value.networkScope == networkScope && old.discontinuity == key.discontinuity &&
                        old.durationUs == key.durationUs && old.startUs >= 0 && old.startUs < key.startUs &&
                        (key.startUs-old.startUs) % key.durationUs == 0L &&
                        old.startUs-at > -old.durationUs && (old.startUs-at)/old.durationUs < 2L
                }.sortedByDescending { it.value.bytes.size }.take(4)
                // Prove this trade independently. Never mix in a different
                // network, programme or a reservation from the normal plan.
                free=cap-fragmentBytes
                freeSlots=slots-fragments.size
                val planned = linkedSetOf<FragmentKey>()
                for ((old, value) in victims) {
                    planned.add(old)
                    free+=value.bytes.size
                    freeSlots++
                    if (free>=bytes.size && freeSlots>=1) break
                }
                if (free>=bytes.size && freeSlots>=1) {
                    if (!committedMainOnly() || nowMs()>=expires) return reject("RETIRED_OWNER_CHANGED")
                    retiredCameras=planned
                }
            }
            if (free<bytes.size || freeSlots<1) {
                rewindKept++
                capacityMissMs=nowMs()
                distantBypassAt=now
                distantBypassBytes+=bytes.size
                removed(key,"DISTANT_BYPASS")
                return reject("DISTANT_BYPASS")
            }
            // Preserve closer copies. Trim the farthest first, only after
            // proving sufficient space without touching reservations.
            // A larger replacement needs the same victim ordering as a
            // new key. Credit only the bytes and slot it actually replaces.
            val extraSlots = if (priorSize == 0) 1 else 0
            while (fragmentBytes - priorSize + bytes.size > cap || fragments.size + extraSlots > slots) {
                // Preserve companion lanes at the incoming programme
                // boundary. A farthest-first search alone evicted three
                // cameras from group 259 while adding its broadcast.
                // Keep the same eligibility, network and rewind guards.
                var old: FragmentKey? = null
                var best = -1
                for ((candidate, entry) in fragments) {
                    if (candidate == key || entry.copies != 0) continue
                    if (retiredCameras != null) {
                        if (candidate !in retiredCameras) continue
                    } else if (!reclaimable(candidate,entry)) continue
                    val priority = when {
                        candidate.startUs-at <= -10_000_000L-candidate.durationUs -> 4
                        candidate.startUs > key.startUs -> 3
                        // A shared init fingerprint is common across drivers. Protect
                        // the previous range only on this exact media resource, never
                        // ahead of a companion or a current/future programme input.
                        app.grandvisor.CameraDeliveryPolicy.RETAIN_PRIOR &&
                            candidate.durationUs in 1L..Long.MAX_VALUE/2 && candidate.startUs <= at &&
                            at-candidate.startUs in candidate.durationUs until 2*candidate.durationUs &&
                            candidate.uri == key.uri && candidate.initDigest == key.initDigest &&
                            candidate.discontinuity == key.discontinuity && entry.programme == programme &&
                            entry.networkScope == networkScope -> 1
                        candidate.startUs <= at-candidate.durationUs -> 2
                        candidate.startUs == key.startUs -> 0
                        else -> 1
                    }
                    val prior = old
                    if (prior == null || priority > best || priority == best &&
                        (if (priority == 3) candidate.startUs > prior.startUs
                         else candidate.startUs < prior.startUs)) {
                        old = candidate
                        best = priority
                    }
                }
                if (old == null) break
                val victim=fragments.remove(old) ?: break
                fragmentBytes-=victim.bytes.size
                if (old.startUs>at) distantReclaimed+=victim.bytes.size else playedReclaimed+=victim.bytes.size
                retireFragment(victim)
                if (retiredCameras != null) {
                    rolling=true
                    removed(old,"RETIRED_ONBOARD")
                } else if (rotated(old,victim)) {
                    rolling=true
                    removed(old,"LAYOUT_ROTATION")
                } else removed(old,"CLOSER_DEMAND")
            }
        }
        if (nowMs()>=expires) {
            accountFragments()
            return reject("EXPIRED_ADMISSION")
        }
        // Replace the same response; never renew its lifetime on a cache hit.
        if (fragments[key]?.copies?.let { it > 0 } == true) return reject("COPY_IN_PROGRESS")
        val replaced = fragments.remove(key)
        if (replaced != null) {
            removed(key,"REPLACED")
            fragmentBytes-=replaced.bytes.size
            retireFragment(replaced)
        }
        evictOptional(cap-bytes.size,slots,key)
        evictDemand(cap-bytes.size,slots,key)
        if (fragmentBytes + retiringFragmentBytes + bytes.size > totalCap || fragments.size >= slots) {
            accountFragments()
            return reject("COPY_LIMIT")
        }
        val stored=bytes.copyOf()
        if (nowMs()>=expires) {
            stored.fill(0)
            accountFragments()
            return reject("EXPIRED_COPY")
        }
        lookups.addAndGet(Lookup.FRAGMENT_STORE_BYTES.ordinal,stored.size.toLong())
        val prefetched = optional || warmReceipt != null
        // Retain just-completed foreground inputs for the following edit, in
        // the existing cache. At most two new pins for one parent, with a
        // quarter-budget ceiling. Hard pressure and source expiry still win.
        val handoff = !prefetched && !programme && networkScope != null && replaySnapshots &&
            editAt?.let { now-it in 0L..2500L } == true &&
            fragments.count { it.value.cameraUntil > now } < 2 &&
            fragments.filterValues { it.cameraUntil > now }.values.sumOf { it.bytes.size.toLong() } + stored.size <= cap/4 &&
            fragments.none { (old,e) -> e.cameraUntil > now && (old.startUs != key.startUs ||
                old.discontinuity != key.discontinuity || e.networkScope != networkScope) }
        fragments[key]=FragmentEntry(stored,expires,warmReceipt,networkScope,optional,programme=programme || replaced?.programme == true,
            usage=FragmentUsage(mediaEpoch,stored.size,prefetched,early),rolling=rolling,
            cameraUntil=when {
                early != null && !early.timingOnly -> minOf(now+2_500L,expires)
                handoff -> minOf(now+700L,expires)
                else -> 0L
            })
        if (rolling) rollingStores++
        storedBytes+=bytes.size
        if (prefetched) prefetchedStoredBytes+=stored.size
        if (app.grandvisor.DiagnosticLogs.recording) {
            val trace=cacheTrace(key)
            trace.reason=null
            if (removalSerial++ < 1024) android.util.Log.i("GrandVisorSingleDecoder",
                "CAMERA_CACHE_RESIDENT epoch=$mediaEpoch cacheId=${trace.id} startUs=${key.startUs} " +
                    "programme=$programme optional=$optional bytes=${bytes.size} cap=$cap rolling=$rolling rollingStores=$rollingStores handoff=$handoff")
        }
        warmReceipt?.preparedFragment()
        fragmentBytes+=bytes.size
        peakBytes=maxOf(peakBytes,fragmentBytes)
        accountFragments()
        return true
    }
    private fun prune():Long{
        adoptOrdinaryIndex()
        if(nativeMetadataBytes>0L&&indexMode()!=IndexMode.CANDIDATE)retireNativeMetadataLocked()
        val now=nowMs()
        if (now >= idleExpiry) pruneIdle(now)
        val expired=fragments.entries.iterator()
        var changed=false
        while(expired.hasNext()){
            val e=expired.next()
            if(e.value.expires<=now){
                removed(e.key,"EXPIRED")
                fragmentBytes-=e.value.bytes.size;retireFragment(e.value);expired.remove();changed=true
            }
        }
        if(changed)accountFragments()
        var metadataChanged=false
        if(now>=nextMetadataExpiry){
            if(ownedMutation({it.pruneOwned(now)},{expiredMetadata(it,now)},now))return now
            nextMetadataExpiry=Long.MAX_VALUE
            val lists=playlists.entries.iterator()
            while(lists.hasNext()){
                val entry=lists.next().value
                if(entry.expires<=now){
                    metadataChanged=true
                    count(Lookup.PLAYLIST_EXPIRED)
                    retirePlaylist(entry)
                    lists.remove()
                } else nextMetadataExpiry=minOf(nextMetadataExpiry,entry.expires)
            }
            val iterator=inits.entries.iterator()
            while(iterator.hasNext()){
                val entry=iterator.next().value
                if(entry.expires<=now){
                    metadataChanged=true
                    count(Lookup.INIT_EXPIRED)
                    retireInit(entry);iterator.remove()
                } else nextMetadataExpiry=minOf(nextMetadataExpiry,entry.expires)
            }
        }
        if(metadataChanged)accountMetadata()
        // Create the observer while the cache is still empty, before the
        // first insert. Candidate fast-path lookup otherwise never attaches.
        if(metadataChanged || indexMode()!=IndexMode.CANDIDATE || indexShadow==null)
            indexObserver()?.prune(now,playlists.keys,inits.keys)
        return now
    }
    private fun clearPlaylistWeight(value: HlsPlaylist): Int? {
        if(value.tags.any{it.startsWith("#EXT-X-SESSION-KEY:")||
            (it.startsWith("#EXT-X-KEY:")&&!it.contains("METHOD=NONE"))})return null
        if(value is HlsMultivariantPlaylist && value.sessionKeyDrmInitData.isNotEmpty())return null
        if(value is HlsMediaPlaylist && value.segments.any{it.drmInitData!=null||
            it.fullSegmentEncryptionKeyUri!=null||it.initializationSegment?.drmInitData!=null||
            it.initializationSegment?.fullSegmentEncryptionKeyUri!=null})return null
        // Master parsing context is part of the key. A growing playlist is
        // never admitted, even if a caller accidentally attempts to publish it.
        val weight=when(value){
            is HlsMediaPlaylist->if(value.hasEndTag)value.segments.size+1 else return null
            is HlsMultivariantPlaylist->value.variants.size+value.audios.size+value.subtitles.size+1
            else->return null
        }
        if(weight>MAX_SINGLE_WEIGHT)return null
        return weight
    }

    private fun metadataExpiry(now: Long, ttl: Long, deadline: Long?): Long {
        if (deadline == null) return now + ttl.coerceAtMost(MAX_TTL)
        val limit = if (replaySnapshots) REPLAY_METADATA_MS else MAX_TTL
        return minOf(deadline, now + limit)
    }

    @Synchronized private fun rememberPlaylist(epoch:Long,key:PlaylistKey,value:HlsPlaylist,ttl:Long,warmup:Boolean,raw:ByteArray?,rawScope:Any?,expiresAtMs:Long?,receipt:WarmReceipt?,parseOnly:Boolean=false): Boolean {
        if (parseOnly != (key.verifiedBody != null)) return false
        val now=nowMs()
        val expires = metadataExpiry(now, ttl, expiresAtMs)
        if(epoch!=generation||expires<=now)return false
        val weight = clearPlaylistWeight(value) ?: return false
        prune()
        val limit = receipt?.headerLimit ?: 0
        if (limit > 0) {
            if (!replaySnapshots || !mediaAllowed || !warmup || parseOnly || rawScope == null ||
                value is HlsMediaPlaylist && value.protectionSchemes != null ||
                key in playlists || key in idleLists || idleLists.size >= 2*limit ||
                idleLists.values.sumOf { it.weight } + weight > limit*1_600) return false
            idleLists[key] = PlaylistEntry(value,expires,weight,rawScope=rawScope,unusedWarmup=true)
            accountIdle()
            return true
        }
        // Account for the replaced body only under pressure. Looking it up with
        // get() would promote the old key even when a parse-only write fails.
        val safeRaw = raw?.takeIf { rawScope != null && it.size in 1..512*1024 }?.let { bytes ->
            val excess = playlistRawBytes + bytes.size - 2*1024*1024
            if (excess > 0 && (playlists.entries.firstOrNull { it.key == key }?.value?.raw?.size ?: 0) < excess) {
                count(Lookup.PLAYLIST_RAW_CAPACITY_DENIED)
                null
            } else storePayload(bytes)
        }
        if (nowMs() >= expires) {
            safeRaw?.retire()
            return false
        }
        if (parseOnly) {
            if (safeRaw == null) return false
            count(Lookup.PARSE_BODY_STORED)
        }
        playlists.put(key,PlaylistEntry(value,expires,weight,safeRaw,rawScope,warmup,receipt.takeIf { warmup }))
            ?.let(::retirePlaylist)
        playlistRawBytes+=safeRaw?.size?:0
        safeRaw?.let{chargePayload(it,1)}
        playlistWeight+=weight
        nextMetadataExpiry=minOf(nextMetadataExpiry,expires)
        val admittedSize = playlists.size
        val owned=ownedMutation({it.putOwned(1,key,rawScope,expires,weight,warmup)})
        if(!owned){
            while(playlists.size>MetadataIndexShadow.MAX_PLAYLISTS||playlistWeight>MAX_PLAYLIST_WEIGHT){
                val i=playlists.entries.iterator()
                val old=i.next().value
                retirePlaylist(old);i.remove()
            }
            accountMetadata()
            indexObserver()?.put(1,key,rawScope,expires,weight,warmup,playlists.keys,inits.keys)
        }
        repeat(admittedSize - playlists.size) { count(Lookup.PLAYLIST_CAPACITY_EVICTED) }
        if (warmup) count(Lookup.WARMED_PLAYLIST_STORED)
        return true
    }
    // Only the owner of a reservation may publish. Limit transient work
    // independently of installed entries and retain the incumbent on failure.
    private val copyingInit = mutableSetOf<InitKey>()
    private var copyingInitBytes = 0L
    private fun rememberInit(epoch:Long,key:InitKey,bytes:ByteArray,ttl:Long,warmup:Boolean,proof:DirectInitProof?=null,
            receipt:WarmReceipt?=null,networkScope:Any?=null,expiresAtMs:Long?=null): Boolean {
        if ((expiresAtMs==null && ttl<=0) || bytes.size !in 1..MAX_INIT_ENTRY_BYTES) return false
        val limit=receipt?.headerLimit ?: 0
        val previous:InitEntry?
        val expires:Long
        val ticket:Long
        val charge=Any()
        synchronized(this) {
            if (epoch!=generation || copyingInit.size>=4 || copyingInitBytes+bytes.size>256L*1024 ||
                key in copyingInit) return false
            prune()
            val now=nowMs()
            expires=metadataExpiry(now,ttl,expiresAtMs)
            if (expires<=now) return false
            previous=currentInitEntry(key)
            if (limit>0 && (!mediaAllowed || !warmup || !replaySnapshots || networkScope==null ||
                    previous!=null || idleInits.size>=limit)) return false
            ticket=mediaEpoch
            copyingInit.add(key)
            copyingInitBytes+=bytes.size
            memoryLedger.record(charge,app.grandvisor.MediaMemoryAccounting.Kind.ARCHIVE_CACHE,bytes.size.toLong())
        }
        var staged:MetadataPayload?=null
        try {
            // Keep the scan, digest and JNI/storage allocation off the cache lock.
            if ((0..bytes.size-4).any { i -> bytes[i]==112.toByte() && bytes[i+1]==115.toByte() &&
                    bytes[i+2]==115.toByte() && bytes[i+3]==104.toByte() }) return false
            val digest=if (replaySnapshots && networkScope!=null) ClearMediaDigest.digest(bytes) else null
            val payload=if (limit>0) HeapPayload(bytes.copyOf()) else storePayload(bytes)
            staged=payload
            synchronized(this) {
                if (epoch!=generation || ticket!=mediaEpoch || previous!==currentInitEntry(key) ||
                    nowMs()>=expires) return false
                if (limit>0) {
                    if (!mediaAllowed || idleInits.size>=limit) return false
                    idleInits[key]=InitEntry(payload,expires,true,networkScope=networkScope,scopedDigest=digest)
                    staged=null
                    accountIdle()
                    return true
                }
                val removed=inits.put(key,InitEntry(payload,expires,warmup,proof,
                    receipt.takeIf{warmup},networkScope,digest))
                staged=null
                removed?.let(::retireInit)
                initBytes+=payload.size
                chargePayload(payload,1)
                nextMetadataExpiry=minOf(nextMetadataExpiry,expires)
                val admittedSize = inits.size
                val owned=ownedMutation({it.putOwned(2,key,networkScope,expires,payload.size,warmup)})
                if(!owned){
                    while(inits.size > MAX_INIT_ENTRIES || initBytes > MAX_INIT_BYTES){
                        val i=inits.entries.iterator();val old=i.next().value
                        retireInit(old);i.remove()
                    }
                    accountMetadata()
                    indexObserver()?.put(2,key,networkScope,expires,payload.size,warmup,playlists.keys,inits.keys)
                }
                repeat(admittedSize - inits.size) { count(Lookup.INIT_CAPACITY_EVICTED) }
                if (warmup) count(Lookup.WARMED_INIT_STORED)
                return true
            }
        } finally {
            try { staged?.retire() } finally {
                synchronized(this) {
                    copyingInit.remove(key)
                    copyingInitBytes-=bytes.size
                    memoryLedger.record(charge,app.grandvisor.MediaMemoryAccounting.Kind.ARCHIVE_CACHE,0L)
                }
            }
        }
    }
    companion object {
        private val traceIds = java.util.concurrent.atomic.AtomicLong()
        // Ten video init segments plus programme audio, within the previous byte ceiling.
        const val MAX_INIT_ENTRIES = MetadataIndexShadow.MAX_INITS
        const val MAX_INIT_ENTRY_BYTES = MetadataIndexShadow.MAX_INIT_ENTRY_BYTES
        const val MAX_INIT_BYTES = MetadataIndexShadow.MAX_INIT_BYTES
        // Match metadata_index.rs. Eight 1396-segment cameras, their masters,
        // commentary and two subtitle tracks must fit together after retirement.
        private const val MAX_SINGLE_WEIGHT=12_000
        private const val MAX_PLAYLIST_WEIGHT=16_384
        const val MAX_TTL=30_000L
        // Only the local verified finite snapshot with missing HTTP lifetime
        // can originate this deadline. Explicit HTTP freshness stays capped at
        // MAX_TTL and absolute deadlines never slide on a hit.
        const val REPLAY_METADATA_MS=45_000L
        // A programme can buffer almost 50 s ahead of the user's clock.
        // Include one 10 s rewind. Byte, slot and network scope limits apply.
        const val PLAYBACK_WINDOW_MS=60_000L
        const val BASE_FRAGMENT_BYTES=16L*1024*1024
        const val MAX_FRAGMENT_BYTES=4*BASE_FRAGMENT_BYTES
        fun entryLimit(cap:Long) = when {
            cap >= MAX_FRAGMENT_BYTES -> 48
            cap >= 3*BASE_FRAGMENT_BYTES -> 36
            cap > BASE_FRAGMENT_BYTES -> 24
            cap == BASE_FRAGMENT_BYTES -> 16
            else -> 8
        }
        // Keeping already downloaded bytes does not require speculative downloads.
        fun replayBudget(available:Long,heap:Long,expansionAllowed:Boolean,wide:Boolean=false,
                         retained:Long=0L, recentlyFull:Boolean=false):Long {
            // A cached byte has already reduced free heap. Give credit only
            // for retaining an existing tier, never for entering a larger one.
            fun room(cap:Long,threshold:Long) = heap>=threshold ||
                retained>cap-BASE_FRAGMENT_BYTES && heap>=threshold-minOf(cap,retained)
            // For a measured capacity miss on a busy wide replay, charge the
            // incremental allocation. Preserve 288 MiB AFTER filling the tier.
            val incremental = MAX_FRAGMENT_BYTES-retained.coerceIn(0L,MAX_FRAGMENT_BYTES)
            val pressuredWindow = recentlyFull && retained>=BASE_FRAGMENT_BYTES &&
                heap>=288L*1024*1024+incremental
            if (wide && expansionAllowed && available >= 2048L*1024*1024 &&
                (room(MAX_FRAGMENT_BYTES,384L*1024*1024) || pressuredWindow)) return MAX_FRAGMENT_BYTES
            if (wide && expansionAllowed && available >= 1536L*1024*1024 && room(3*BASE_FRAGMENT_BYTES,288L*1024*1024)) return 3*BASE_FRAGMENT_BYTES
            if (available >= 1024L*1024*1024 && room(2*BASE_FRAGMENT_BYTES,320L*1024*1024)) return 2*BASE_FRAGMENT_BYTES
            return minOf(BASE_FRAGMENT_BYTES,available/32,heap/16).coerceAtLeast(0L)
        }
    }
}
