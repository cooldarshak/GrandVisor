package app.grandvisor.cast.local

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.manifest.Representation
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.DiagnosticLogs
import app.grandvisor.MediaMemoryAccounting
import app.grandvisor.tiled.CmafHttpReader
import app.grandvisor.tiled.NativeStitchingDeviceBudget
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Signal the validated manifest independently of optional initializer reads.
 * Only the owner that validated the preparation key can adopt the cache.
 * Cancelling a waiter must never cancel a producer still owned elsewhere. */
internal class ReceiverManifestSignal {
    private val resolved = CompletableDeferred<Boolean>()
    val pending: Boolean get() = !resolved.isCompleted

    fun publish() { resolved.complete(true) }
    fun finish() { resolved.complete(false) }

    suspend fun joinWithin(waitMs: Long, current: () -> Boolean): Boolean {
        if (!current()) return false
        val ready = when {
            !pending -> resolved.await()
            waitMs <= 0L -> false
            else -> withTimeoutOrNull(waitMs) { resolved.await() } == true
        }
        return ready && current()
    }
}

/** One-use startup bytes for a single paired replay load. All requests go
 * through the same scoped relay transport. Widevine still owns licences and
 * decryption. A stale or mismatched read uses the normal network loader. */
@OptIn(UnstableApi::class)
internal class ReceiverReplayStartup(
    private val progressiveScope: CoroutineScope? = null,
    private val loadId: String? = null,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : AutoCloseable {
    private data class Entry(val bytes: ByteArray, val expiresAtMs: Long)
    private val staged = LinkedHashMap<Uri, Entry>()
    private var mediaRead: ReceiverProgressiveRead? = null
    private var mediaExpiresAtMs = 0L
    private val motion = Mutex()
    private var accepting = true
    private var closed = false

    /** Exact programme boundary and the four relay resources it addresses. */
    data class CutResources internal constructor(val programmeTimeUs: Long, internal val resources: List<Uri>)

    /** Ordinary startup has the same verified resource dependencies as a
     * moving cut. Reuse its three-worker limit and one shared byte ceiling. */
    suspend fun prepare(manifest: DashManifest, originMs: Long, positionMs: Long, programme: Int,
                        factory: DataSource.Factory) =
        prepareMotion(manifest, originMs, positionMs, programme, factory, MAX_BYTES)

    /** Stage a parsed offer without touching Media3, its programme clock or DRM. */
    fun prepareManifest(uri: Uri, factory: DataSource.Factory, limit: Int,
                        accept: (DashManifest) -> Boolean): DashManifest? {
        if (!mayStage(uri)) return null
        val response = CmafHttpReader(factory).read(DataSpec.Builder().setUri(uri).build(), limit, verifyEnd = true)
        val bytes = response.bytes
        var transferred = false
        try {
            if (response.uri != uri) return null
            val manifest = ByteArrayInputStream(bytes).use { DashManifestParser().parse(uri, it) }
            if (!accept(manifest)) return null
            val age = if (manifest.dynamic) DYNAMIC_MANIFEST_AGE_MS else MAX_AGE_MS
            transferred = remember(uri, bytes, age)
            return manifest.takeIf { transferred }
        } finally {
            if (!transferred) bytes.fill(0)
        }
    }

    /** These two immutable resources do not depend on the future playhead. */
    suspend fun prepareInitializers(manifest: DashManifest, programme: Int, factory: DataSource.Factory) {
        val chosen = startupRepresentations(manifest, programme) ?: return
        val resources = initializers(chosen) ?: return
        stageInitializers(resources, factory)
    }

    /** A paired clear archive publishes immutable playlists in one exact
     * relay directory. This stage has no player, network credentials or DRM. */
    internal data class ArchiveStartup(val initializers: Set<Uri>, val video: Uri?)

    suspend fun prepareArchiveHls(master: Uri, factory: DataSource.Factory, positionMs: () -> Long): ArchiveStartup? {
        val audio = archiveResource(master, "audio.m3u8") ?: return null
        val video = archiveResource(master, "video.m3u8") ?: return null
        runInterruptible(Dispatchers.IO) {
            stageHls(master, factory) { playlist ->
                val hls = playlist as? HlsMultivariantPlaylist
                hls != null && hls.variants.singleOrNull()?.url == video &&
                    hls.audios.singleOrNull()?.url == audio && hls.sessionKeyDrmInitData.isEmpty()
            }
        } ?: return null
        val playlists = coroutineScope {
            val selectedAudio = async { runInterruptible(Dispatchers.IO) { stageHlsMedia(audio, factory) } }
            val selectedVideo = async { runInterruptible(Dispatchers.IO) { stageHlsMedia(video, factory) } }
            listOf(selectedAudio.await() ?: return@coroutineScope null, selectedVideo.await() ?: return@coroutineScope null)
        } ?: return null
        val maps = playlists.mapIndexedNotNull { index, playlist ->
            val maps = playlist.segments.mapNotNull { it.initializationSegment }
            val map = maps.firstOrNull()?.takeIf { candidate ->
                candidate.byteRangeOffset == 0L && candidate.byteRangeLength == C.LENGTH_UNSET.toLong() &&
                    maps.all { it.url == candidate.url && it.byteRangeOffset == candidate.byteRangeOffset &&
                        it.byteRangeLength == candidate.byteRangeLength }
            }
            val name = map?.url ?: return@mapIndexedNotNull null
            val expected = if (index == 0) ARCHIVE_AUDIO_RESOURCE.matches(name) else name == "init.mp4"
            name.takeIf { expected }?.let { archiveResource(master, it) }
        }.toSet()
        val startupVideo = if (maps.any { it.lastPathSegment == "init.mp4" })
            archiveVideoAt(master, playlists[1], positionMs()) else null
        return ArchiveStartup(maps, startupVideo)
    }

    private fun archiveVideoAt(master: Uri, playlist: HlsMediaPlaylist, positionMs: Long): Uri? {
        if (positionMs !in 0L..604_800_000L || playlist.mediaSequence != 0L) return null
        val atUs = positionMs * 1_000L
        val found = playlist.segments.binarySearchBy(atUs) { it.relativeStartTimeUs }
        val index = if (found < 0) -found - 2 else found
        val segment = playlist.segments.getOrNull(index) ?: return null
        val map = segment.initializationSegment ?: return null
        if (atUs - segment.relativeStartTimeUs !in 0L until segment.durationUs ||
            segment.hasGapTag || segment.byteRangeOffset != 0L ||
            segment.byteRangeLength != C.LENGTH_UNSET.toLong() || segment.url != "s-$index.m4s" ||
            map.url != "init.mp4" || map.byteRangeOffset != 0L ||
            map.byteRangeLength != C.LENGTH_UNSET.toLong()) return null
        return archiveResource(master, segment.url)
    }

    /** Warm only the selected immutable video parent. Reserve the existing
     * map allowance separately, so a large body cannot starve the maps.
     * LOAD may seal the cache at any time and never waits on either read. */
    suspend fun prepareArchiveResources(startup: ArchiveStartup, factory: DataSource.Factory,
                                        videoFactory: DataSource.Factory?, videoBudget: suspend () -> Int) = coroutineScope {
        val playlistBytes = synchronized(this@ReceiverReplayStartup) { staged.values.sumOf { it.bytes.size } }
        launch { stageInitializers(startup.initializers, factory) }
        val video = startup.video
        if (video != null && videoFactory != null) launch {
            val bodyLimit = videoBudget().coerceIn(0, MAX_MOTION_BYTES) - playlistBytes - AUDIO_BYTES - VIDEO_INIT_BYTES
            if (bodyLimit > 0) stageVideo(video, videoFactory, bodyLimit)
        }
    }

    private suspend fun stageVideo(uri: Uri, factory: DataSource.Factory, limit: Int) {
        val scope = progressiveScope
        if (scope == null) {
            runInterruptible(Dispatchers.IO) { fill(listOf(uri), SharedMotionBudget(factory, limit), limit) }
            return
        }
        val read = synchronized(this) {
            if (!mayStage(uri) || mediaRead != null) return
            mediaExpiresAtMs = now() + MAX_AGE_MS
            ReceiverProgressiveRead(uri, factory, limit, scope, loadId).also { mediaRead = it }
        }
        try {
            read.stage()
        } finally {
            synchronized(this) {
                if (mediaRead === read && accepting && !read.complete()) {
                    // Keep the cancelled producer attached until its owner
                    // retires. An optional retarget must not double-charge it.
                    read.close()
                }
            }
        }
    }

    private suspend fun retireMediaUnless(video: Uri?) {
        val old = synchronized(this) {
            val read = mediaRead ?: return
            if (read.uri == video && now() < mediaExpiresAtMs && read.complete()) return
            read.close()
            read
        }
        old.awaitRetirement()
        synchronized(this) { if (mediaRead === old) mediaRead = null }
    }

    /** Up to two exact paired-relay maps, independently downloadable. Keep
     * resident playlists and the same map byte cap through re-entry. */
    private suspend fun stageInitializers(resources: Set<Uri>, factory: DataSource.Factory) {
        if (resources.size !in 1..2) return
        motion.withLock {
            val missing = synchronized(this) {
                if (!accepting || closed) return
                resources.filterNot { resident(it) }
            }
            if (missing.isEmpty()) return
            val remaining = synchronized(this) {
                AUDIO_BYTES + VIDEO_INIT_BYTES - resources.sumOf { staged[it]?.bytes?.size ?: 0 }
            }
            if (remaining <= 0) return
            val transport = SharedMotionBudget(factory, remaining)
            coroutineScope {
                for (uri in missing) launch {
                    runInterruptible(Dispatchers.IO) { fill(listOf(uri), transport, remaining) }
                }
            }
        }
    }

    private fun stageHlsMedia(uri: Uri, factory: DataSource.Factory): HlsMediaPlaylist? =
        stageHls(uri, factory) { playlist ->
            val media = playlist as? HlsMediaPlaylist
            media != null && media.hasEndTag && media.segments.isNotEmpty() && media.protectionSchemes == null &&
                media.segments.all { it.drmInitData == null && it.fullSegmentEncryptionKeyUri == null &&
                    it.initializationSegment?.drmInitData == null &&
                    it.initializationSegment?.fullSegmentEncryptionKeyUri == null } &&
                media.tags.none { it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:") }
        } as? HlsMediaPlaylist

    private fun stageHls(uri: Uri, factory: DataSource.Factory, accept: (HlsPlaylist) -> Boolean): HlsPlaylist? {
        if (!mayStage(uri)) return null
        val response = CmafHttpReader(factory).read(DataSpec.Builder().setUri(uri).build(), MAX_HLS_PLAYLIST_BYTES,
            verifyEnd = true)
        val bytes = response.bytes
        var transferred = false
        try {
            if (response.uri != uri) return null
            val playlist = ByteArrayInputStream(bytes).use { HlsPlaylistParser().parse(uri, it) }
            if (!accept(playlist)) return null
            transferred = remember(uri, bytes)
            return playlist.takeIf { transferred }
        } finally {
            if (!transferred) bytes.fill(0)
        }
    }

    private fun archiveResource(master: Uri, name: String): Uri? {
        if (master.lastPathSegment != "master.m3u8" || !ARCHIVE_RESOURCE.matches(name)) return null
        val directory = master.encodedPath?.substringBeforeLast('/') ?: return null
        return master.buildUpon().encodedPath("$directory/$name")
            .clearQuery().fragment(null).build()
    }

    /** A new joint cut may become necessary while the first exact LAN
     * transfer is running. Keep only unexpired, byte-identical resources of
     * this immutable relay offer. Drop obsolete media before reserving more. */
    @Synchronized private fun retained(resources: List<Uri>, budget: Int, manifest: Uri?): Map<Uri, Int>? {
        if (!accepting || closed) return null
        val at = now()
        val manifestBytes = manifest?.let(staged::get)?.takeIf { at < it.expiresAtMs }?.bytes?.size ?: 0
        val preparedMedia = mediaRead?.takeIf { it.uri in resources && at < mediaExpiresAtMs && it.complete() }
        val mediaBytes = preparedMedia?.readyBytes() ?: 0
        var remaining = budget - manifestBytes - mediaBytes
        if (remaining < 0) return null
        val entries = staged.iterator()
        while (entries.hasNext()) {
            val (uri, entry) = entries.next()
            if (uri == manifest && at < entry.expiresAtMs) continue
            if (uri !in resources || at >= entry.expiresAtMs || entry.bytes.size > remaining) {
                entries.remove()
                release(entry.bytes)
            } else remaining -= entry.bytes.size
        }
        return staged.mapValuesTo(linkedMapOf()) { it.value.bytes.size }.apply {
            if (preparedMedia != null) put(preparedMedia.uri, mediaBytes)
        }
    }

    /** ComposedCmafRelay publishes exact Content-Length. On tight heaps charge
     * it at open, before CmafHttpReader allocates. This keeps the same total
     * ceiling without withholding a fixed slice from a near-limit video.
     * An unknown length cannot safely share this speculative allocation.
     * Media3's normal loader and its authorized transport stay unchanged. */
    private class SharedMotionBudget(private val factory: DataSource.Factory, private var free: Int) :
        DataSource.Factory {
        @Synchronized private fun reserve(size: Long) {
            if (size <= 0L || size > free) throw java.io.IOException("Unbounded receiver warmup")
            free -= size.toInt()
        }

        override fun createDataSource(): DataSource {
            val upstream = factory.createDataSource()
            return object : DataSource by upstream {
                override fun open(dataSpec: DataSpec): Long = upstream.open(dataSpec).also { reserve(it) }
            }
        }
    }

    /** Scope the stage to one exact receiver cut. Only the media transports
     * may exceed the manifest cap. No decoded output or key material is held.
     * All parallel reads either reserve the exact resource or have disjoint
     * byte limits. Never increase the device's memory or worker limit. */
    suspend fun prepareMotion(manifest: DashManifest, originMs: Long, positionMs: Long, programme: Int,
                              factory: DataSource.Factory, budget: Int) {
        if (budget !in 1..MAX_MOTION_BYTES) {
            motion.withLock {
                retireMediaUnless(null)
                retained(emptyList(), 0, null)
            }
            return
        }
        val resources = startupResources(manifest, originMs, positionMs, programme)?.toList() ?: return
        prepareResources(resources, factory, budget, progressiveVideo = progressiveScope != null)
    }

    fun planCut(manifest: DashManifest, originUs: Long, cut: ReceiverReplayWindow.AlignedCut,
                programme: Int): CutResources? {
        if (originUs < 0L || cut.programmeTimeUs < originUs || cut.programmeTimeUs > 604_800_000_000L)
            return null
        val resources = startupResourcesAt(manifest, cut.programmeTimeUs - originUs, programme, exactCut = true)
            ?: return null
        return CutResources(cut.programmeTimeUs, resources.toList())
    }

    /** Rebind a staged cut to the exact current manifest, clock origin and programme. */
    fun matchesCut(plan: CutResources, manifest: DashManifest, originUs: Long,
                   cut: ReceiverReplayWindow.AlignedCut, programme: Int): Boolean =
        planCut(manifest, originUs, cut, programme) == plan

    suspend fun prepareCut(plan: CutResources, factory: DataSource.Factory, budget: Int, manifest: Uri? = null,
                           progressiveVideo: Boolean = false) {
        if (budget !in 1..MAX_MOTION_BYTES) return
        prepareResources(plan.resources, factory, budget, manifest, progressiveVideo)
    }

    private suspend fun prepareResources(resources: List<Uri>, factory: DataSource.Factory,
                                         budget: Int, manifest: Uri? = null, progressiveVideo: Boolean = false) {
        motion.withLock {
            retireMediaUnless(resources.getOrNull(3))
            val held = retained(resources, budget, manifest) ?: return
            val free = budget - held.values.sum()
            if (free <= 0 || resources.all { it in held }) return
            if (resources.size != 4 || budget < MIN_PARALLEL_BYTES) {
                runInterruptible(Dispatchers.IO) {
                    fill(resources.filterNot { it in held }, factory, free)
                }
                return
            }
            // The paired relay has three transport workers. Start the largest
            // body without waiting on its initialization. Automatic cuts
            // still require all four completed resources.
            val tight = budget <= MAX_BYTES
            val transport = if (tight) SharedMotionBudget(factory, free) else factory
            val audio = listOf(resources[0], resources[2])
            val audioRemaining = if (tight) free else AUDIO_BYTES - audio.sumOf { held[it] ?: 0 }
            val initBytes = if (tight) free else held[resources[1]] ?: VIDEO_INIT_BYTES
            val retainedManifestBytes = manifest?.let(held::get) ?: 0
            val mediaBytes = if (tight) free else budget - AUDIO_BYTES - initBytes - retainedManifestBytes
            if (!tight && (audioRemaining < 0 || (held[resources[3]] ?: 0) > mediaBytes)) return
            coroutineScope {
                launch { runInterruptible(Dispatchers.IO) {
                    fill(audio.filterNot { it in held }, transport, audioRemaining)
                } }
                if (resources[3] !in held && mediaBytes > 0) launch {
                    if (progressiveVideo) stageVideo(resources[3], transport, mediaBytes)
                    else runInterruptible(Dispatchers.IO) { fill(listOf(resources[3]), transport, mediaBytes) }
                }
                if (resources[1] !in held) launch { runInterruptible(Dispatchers.IO) {
                    fill(listOf(resources[1]), transport, initBytes)
                } }
            }
        }
    }

    private fun fill(resources: Collection<Uri>, factory: DataSource.Factory, limit: Int) {
        val reader = CmafHttpReader(factory)
        var remaining = limit
        for (uri in resources) {
            if (remaining <= 0 || Thread.currentThread().isInterrupted) break
            val skip = synchronized(this) {
                if (!accepting || closed) return
                resident(uri)
            }
            if (skip) continue
            val response = try {
                reader.read(DataSpec.Builder().setUri(uri).build(), remaining, verifyEnd = true)
            } catch (_: java.io.IOException) {
                // A rolling segment can expire without invalidating the other resources.
                continue
            }
            val bytes = response.bytes
            if (response.uri == uri && remember(uri, bytes)) remaining -= bytes.size else bytes.fill(0)
        }
    }

    /** Delay a moving edit for a cut only when its exact startup bytes are resident. */
    fun coversCut(manifest: DashManifest, originMs: Long, positionMs: Long, programme: Int): Boolean {
        val resources = startupResources(manifest, originMs, positionMs, programme) ?: return false
        return hasResources(resources)
    }

    fun coversCut(plan: CutResources): Boolean = hasResources(plan.resources)

    private fun hasResources(resources: Collection<Uri>): Boolean {
        return synchronized(this) {
            val at = now()
            val completeVideo = mediaRead?.takeIf { at < mediaExpiresAtMs && it.complete() }?.uri
            !closed && resources.all { uri -> uri == completeVideo || staged[uri]?.let { at < it.expiresAtMs } == true }
        }
    }

    private fun startupResources(manifest: DashManifest, originMs: Long, positionMs: Long,
                                 programme: Int): Set<Uri>? {
        if (ReceiverReplayWindow.startPositionMs(manifest, originMs, positionMs) == null) return null
        return startupResourcesAt(manifest, (positionMs - originMs) * 1_000L, programme, exactCut = false)
    }

    private fun startupResourcesAt(manifest: DashManifest, periodPositionUs: Long,
                                   programme: Int, exactCut: Boolean): Set<Uri>? {
        val chosen = startupRepresentations(manifest, programme) ?: return null
        if (manifest.getPeriod(0).startMs != 0L) return null
        val resources = initializers(chosen) ?: return null
        val durationUs = manifest.getPeriodDurationUs(0)
        for (representation in chosen) {
            val base = representation.baseUrls.single().url
            val index = representation.index ?: return null
            if (!index.isExplicit || index.getSegmentCount(durationUs) <= 0L) return null
            val number = index.getSegmentNum(periodPositionUs, durationUs)
            if (exactCut && (index.getTimeUs(number) != periodPositionUs || index.getDurationUs(number, durationUs) <= 0L))
                return null
            val segment = index.getSegmentUrl(number)
            if (segment.start != 0L || segment.length != C.LENGTH_UNSET.toLong()) return null
            // The cache transfers each URI exactly once. An aliased map or
            // segment cannot prove all four reads for this relay cut.
            if (!resources.add(segment.resolveUri(base))) return null
        }
        return resources
    }

    private fun startupRepresentations(manifest: DashManifest, programme: Int): List<Representation>? {
        if (manifest.periodCount != 1) return null
        val period = manifest.getPeriod(0)
        val video = period.adaptationSets.singleOrNull { it.type == C.TRACK_TYPE_VIDEO }?.representations?.singleOrNull()
            ?: return null
        val audio = period.adaptationSets.filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { it.representations }.singleOrNull { it.format.id == NativeAudioControl.representationId(programme) }
            ?: return null
        return listOf(audio, video)
    }

    private fun initializers(chosen: List<Representation>): LinkedHashSet<Uri>? {
        val resources = LinkedHashSet<Uri>()
        for (representation in chosen) {
            val base = representation.baseUrls.singleOrNull()?.url ?: return null
            val init = representation.initializationUri ?: return null
            if (init.start != 0L || init.length != C.LENGTH_UNSET.toLong()) return null
            if (!resources.add(init.resolveUri(base))) return null
        }
        return resources
    }

    @Synchronized fun resident(uri: Uri): Boolean {
        if (now() < mediaExpiresAtMs && mediaRead?.let { it.uri == uri && it.complete() } == true) return true
        val entry = staged[uri] ?: return false
        if (!closed && now() < entry.expiresAtMs) return true
        staged.remove(uri)
        release(entry.bytes)
        return false
    }

    @Synchronized private fun mayStage(uri: Uri) = accepting && !closed && !resident(uri)

    @Synchronized private fun remember(uri: Uri, bytes: ByteArray, ageMs: Long = MAX_AGE_MS): Boolean {
        if (!accepting || closed || bytes.isEmpty() || uri in staged) return false
        staged[uri] = Entry(bytes, now() + ageMs)
        MediaMemoryAccounting.process.record(bytes, MediaMemoryAccounting.Kind.RELAY_EXCLUSIVE, bytes.size.toLong())
        return true
    }

    @Synchronized fun seal(allowIncompleteMedia: Boolean = true): Int {
        accepting = false
        val ready = mediaRead?.takeIf { now() < mediaExpiresAtMs && (allowIncompleteMedia || it.complete()) }
            ?.readyBytes() ?: 0
        if (ready == 0) {
            mediaRead?.close()
            mediaRead = null
        }
        return staged.values.sumOf { it.bytes.size } + ready
    }

    @Synchronized fun sealCut(plan: CutResources): Int? {
        if (!coversCut(plan)) return null
        return seal(allowIncompleteMedia = false)
    }

    private fun ordinaryFullRead(spec: DataSpec): Boolean =
        spec.httpMethod == DataSpec.HTTP_METHOD_GET && spec.httpBody == null &&
            spec.position == 0L && spec.length == C.LENGTH_UNSET.toLong() && spec.httpRequestHeaders.isEmpty()

    @Synchronized private fun claim(spec: DataSpec): ByteArray? {
        if (closed || !ordinaryFullRead(spec)) return null
        val entry = staged.remove(spec.uri) ?: return null
        if (now() < entry.expiresAtMs) return entry.bytes
        release(entry.bytes)
        return null
    }

    @Synchronized private fun claimMedia(spec: DataSpec): ReceiverProgressiveRead? {
        if (closed || accepting || spec.uriPositionOffset != 0L || !ordinaryFullRead(spec)) return null
        val read = mediaRead?.takeIf { it.uri == spec.uri } ?: return null
        mediaRead = null
        if (now() < mediaExpiresAtMs && read.readyBytes() > 0) return read
        read.close()
        return null
    }

    fun factory(network: DataSource.Factory, onPreparedRead: (Uri) -> Unit = {}): DataSource.Factory = DataSource.Factory {
        object : DataSource {
            private val listeners = mutableListOf<TransferListener>()
            private var owner: DataSource? = null
            private var payload: ByteArray? = null

            override fun addTransferListener(transferListener: TransferListener) {
                if (transferListener !in listeners) {
                    listeners += transferListener
                    owner?.addTransferListener(transferListener)
                }
            }

            override fun open(dataSpec: DataSpec): Long {
                check(owner == null)
                val bytes = claim(dataSpec)
                payload = bytes
                return try {
                    if (bytes == null) claimMedia(dataSpec)?.let { read ->
                        val next = read.playerSource()
                        owner = next
                        listeners.forEach(next::addTransferListener)
                        val length = try { next.open(dataSpec) } catch (_: IOException) {
                            owner = null
                            next.close()
                            null
                        }
                        if (length != null) {
                            onPreparedRead(dataSpec.uri)
                            return length
                        }
                    }
                    val next = if (bytes == null) network.createDataSource() else ByteArrayDataSource(bytes)
                    owner = next
                    listeners.forEach(next::addTransferListener)
                    next.open(dataSpec).also {
                        if (bytes != null) {
                            onPreparedRead(dataSpec.uri)
                            if (DiagnosticLogs.recording)
                                android.util.Log.i("PitwallReceiver", "CAST_REPLAY_STARTUP_REUSED bytes=$it")
                        }
                    }
                } catch (error: Throwable) {
                    try { close() } catch (cleanup: Throwable) { if (error !== cleanup) error.addSuppressed(cleanup) }
                    throw error
                }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(owner).read(buffer, offset, length)
            override fun getUri(): Uri? = owner?.uri
            override fun getResponseHeaders(): Map<String, List<String>> = owner?.responseHeaders.orEmpty()
            override fun close() {
                val current = owner.also { owner = null }
                try { current?.close() } finally { payload?.let(::release); payload = null }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        mediaRead?.close()
        mediaRead = null
        staged.values.forEach { release(it.bytes) }
        staged.clear()
    }

    private fun release(bytes: ByteArray) {
        bytes.fill(0)
        MediaMemoryAccounting.process.record(bytes, MediaMemoryAccounting.Kind.RELAY_EXCLUSIVE, 0)
    }

    companion object {
        private const val MIN_PARALLEL_BYTES = 1024 * 1024
        private const val MAX_BYTES = 2 * 1024 * 1024
        private const val VIDEO_INIT_BYTES = 128 * 1024
        private const val AUDIO_BYTES = 512 * 1024
        private const val DYNAMIC_MANIFEST_AGE_MS = 750L
        private const val MAX_HLS_PLAYLIST_BYTES = 448 * 1024
        private val ARCHIVE_AUDIO_RESOURCE = Regex("a-[a-f0-9]{24}")
        private val ARCHIVE_RESOURCE = Regex("(?:audio[.]m3u8|video[.]m3u8|init[.]mp4|a-[a-f0-9]{24}|s-[0-9]+[.]m4s)")
        const val MAX_MOTION_BYTES = 8 * 1024 * 1024
        const val MAX_AGE_MS = 5_000L

        fun motionBudget(memory: NativeStitchingDeviceBudget.Headroom?): Int {
            if (memory == null) return MAX_BYTES
            if (memory.lowMemory || memory.available <= memory.threshold || memory.threshold < 0) return 0
            // Leave room for the incumbent, copies of unknown-length reads and Media3.
            val available = minOf(memory.jvmHeadroom / 8, (memory.available - memory.threshold) / 16)
            return minOf(available, (if (memory.lowRam) MAX_BYTES else MAX_MOTION_BYTES).toLong())
                .coerceAtLeast(0L).toInt()
        }
    }
}
