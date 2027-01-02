package app.grandvisor.cast

import android.net.Uri
import android.os.SystemClock
import app.grandvisor.PlanRMediaTransport
import app.grandvisor.PlanRProduction
import app.grandvisor.tiled.ArchiveFragmentLease
import app.grandvisor.tiled.CmafHttpReader
import app.grandvisor.tiled.HeapFragmentLease
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import app.grandvisor.tiled.HevcArchiveVodSession
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Serves one composed archive HEVC stream to Google's standard media receiver over the LAN. */
internal class SceneCastRelay(val session: HevcArchiveVodSession,
                             private val reader: CmafHttpReader, val address: String,
                             private val peer: InetAddress? = null,
                             tls: app.grandvisor.cast.local.PitwallTls.Session? = null,
                             val programmeLabel: String = session.clockLabel,
                             private val installedQuality: app.grandvisor.CastQualitySnapshot? = null,
                             private val metadataScope: () -> Any? = PlanRMediaTransport::metadataCacheScope) : AutoCloseable {
    private val phaseIndex = linkedMapOf<String, List<app.grandvisor.tiled.ArchivePhaseWindow>>()
    internal fun indexedPhase(resource: String, lowerMs: Long, upperMs: Long, submittedUs: Long): org.json.JSONObject? {
        if (lowerMs !in 0L..604_801_000L || upperMs !in lowerMs..604_801_000L) return null
        val windows = synchronized(phaseIndex) { phaseIndex[resource] } ?: return null
        return windows.singleOrNull { it.submittedPhase(lowerMs*1_000, upperMs*1_000, submittedUs) != null }?.let {
            org.json.JSONObject().put("scope", "INDEXED_RECEIVER_SUBMISSION_INTERVAL")
                .put("entryUs", it.startUs).put("entryEndUs", it.endUs).put("entryFrames", it.frames)
                .put("phase", it.submittedPhase(lowerMs*1_000, upperMs*1_000, submittedUs))
        }
    }

    private val videoOrigins = linkedMapOf<String, List<app.grandvisor.PairedCameraOrigin>>()
    internal fun videoOriginReads(resource: String): List<app.grandvisor.PairedCameraOrigin> =
        synchronized(videoOrigins) { videoOrigins[resource].orEmpty() }

    /** Sender main thread. Tied to the media load that installs these IDs. */
    internal var googleProjection: GoogleArchiveProjection? = null
    internal fun keepsQuality(candidate: app.grandvisor.CastQualitySnapshot,
                              sizes: Map<String,Pair<Int,Int>>) =
        !stopped.get() && installedQuality?.retainInstalled(candidate, actualSourceDimensions, sizes) == true

    internal fun addedArchiveLabels(candidate: app.grandvisor.CastQualitySnapshot): Set<String> =
        if (stopped.get()) emptySet()
        else installedQuality?.addedArchiveLabels(candidate,session.sourceLabels).orEmpty()

    private val random = SecureRandom()
    private val token = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    private val scheme = if (tls == null) "http" else "https"
    private val lease = session.acquireLease()
    private val server = try {
        tls?.mediaServer(CastRelayBinding.address(address)) ?: ServerSocket(0, 16, CastRelayBinding.address(address))
    } catch (error: Exception) {
        lease.close()
        throw error
    }
    /** Direct HLS URL loaded by Google's Default Media Receiver after the Cast session starts. */
    val googleCastMediaUrl = "$scheme://$address:${server.localPort}/s/$token/master.m3u8"
    private val workers = java.util.concurrent.ThreadPoolExecutor(4, 4, 0, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(8))
    private val accepting = Executors.newSingleThreadExecutor()
    private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val stopped = AtomicBoolean(false)
    internal val videoFence = RelayVideoFence()
    private class Successor(val session: HevcArchiveVodSession, val lease: AutoCloseable,
                            val target: Int, parent: ArchiveFragmentLease) : AutoCloseable {
        private val first = java.util.concurrent.atomic.AtomicReference<ArchiveFragmentLease?>(parent)

        fun segment(group: Int): ArchiveFragmentLease {
            if (group == target) first.getAndSet(null)?.let { return it }
            return session.segmentLease(group)
        }

        override fun close() {
            try { first.getAndSet(null)?.close() } finally { lease.close() }
        }
    }

    @Volatile private var successor: Successor? = null

    // This budget belongs to the load, even if its scene publisher restarts.
    private val passiveClaimed = AtomicBoolean(false)
    @Volatile private var passiveFinished = false
    internal val needsBitrateSample: Boolean get() {
        val installed = installedQuality ?: return false
        if (passiveFinished || stopped.get() || !metadataReady || successor != null ||
            !session.hasRelayBitrateEvidence) return false
        val sizes = session.actualSourceDimensions
        return installed.retainInstalled(installed, sizes, sizes)
    }

    internal fun claimBitrateRetry(proof: app.grandvisor.CastQualitySnapshot): Boolean {
        if (!needsBitrateSample || installedQuality?.sameAuthority(proof) != true) return false
        return videoFence.nextVerifiedCut(session.segmentCount) != null &&
            passiveClaimed.compareAndSet(false, true)
    }

    internal fun finishBitrateRetry() { passiveFinished = true }

    /** The caller rechecks receiver/load ownership on its original dispatcher.
     * Only video changes. The URL, audio, captions and all admitted parents
     * remain owned by the original session for the lifetime of the relay. */
    internal suspend fun tryImproveBitrate(candidate: HevcArchiveVodSession,
                                            proof: app.grandvisor.CastQualitySnapshot,
                                            current: () -> Boolean = { true },
                                            eligibleOnboards: Set<String>? = null): Boolean {
        val authority = installedQuality ?: return false
        val sizes = candidate.actualSourceDimensions
        val changed = authority.changedChoices(proof,sizes) ?: return false
        if (changed.isNotEmpty() && (eligibleOnboards != null || session.clockLabel in changed)) return false
        val upgradeLanes = eligibleOnboards ?: changed.takeIf { it.isNotEmpty() }
        fun valid() = current() && authority.changedChoices(proof,sizes) == changed
        if (stopped.get() || !metadataReady || videoFence.nextVerifiedCut(session.segmentCount) == null ||
            !valid()) return false
        try {
            // The receiver keeps reading while we validate the archive.
            // Snapshot the actual cut only after this work has finished.
            val compatible = runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                session.relayBitrateImproves(candidate, programmeLabel, upgradeLanes)
            }
            if (!compatible) return false
            repeat(2) {
                if (stopped.get() || !metadataReady || !valid()) return false
                val expected = videoFence.nextVerifiedCut(session.segmentCount) ?: return false
                val boundary = expected.verifiedEndUs
                val target = expected.admittedGroup + 1
                // Own the pin even if cancellation arrives while returning to the caller.
                var pending: Successor? = null
                try {
                    runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                        if (!session.relayCutCompatible(candidate, target, boundary) ||
                            stopped.get() || videoFence.snapshot() !== expected) return@runInterruptible
                        val parent = candidate.segmentLease(target)
                        try {
                            val duration = candidate.probeGroupDurationUs(target) ?: return@runInterruptible
                            if (videoFence.snapshot() !== expected ||
                                candidate.verifiedParentEndUs(target,parent) != Math.addExact(boundary,duration))
                                return@runInterruptible
                            pending = Successor(candidate, candidate.acquireLease(), target, parent)
                        } finally {
                            if (pending == null) parent.close()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!valid()) return false
                    val prepared = pending
                    if (prepared != null && synchronized(publicationLock) {
                        !stopped.get() && metadataReady && videoFence.reserve(expected,boundary,target,1L) {
                            successor = prepared
                            pending = null
                        }
                    }) return true
                    // Spend the remaining attempt only on a freshly verified cut.
                    if (videoFence.snapshot() === expected) return false
                } finally {
                    pending?.close()
                }
            }
            return false
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            return false
        }
    }

    @Volatile private var releaseFailed = false
    private val releaseCompleted = CompletableDeferred<Unit>()
    /** Archive source dimensions are validated hvcC/SPS values. A retired
     * relay no longer owns quality evidence even if its archive is reused. */
    val actualSourceDimensions: Map<String, Pair<Int, Int>>
        get() = if (stopped.get()) emptyMap() else session.actualSourceDimensions

    internal fun retirementVerified(): Boolean = releaseCompleted.isCompleted && !releaseFailed && server.isClosed &&
        accepting.isTerminated && workers.isTerminated && deadlines.isTerminated && activeSockets.isEmpty() && playlists.retirementVerified()
    internal suspend fun awaitRetirement(): Boolean {
        releaseCompleted.await()
        return !releaseFailed && awaitRelayWorkerTermination(accepting, workers, deadlines) && retirementVerified()
    }
    private val publicationLock = Any()
    private val relayStartedNs = System.nanoTime()
    private val relayId = java.util.UUID.randomUUID().toString()
    internal val diagnosticRelayId get() = relayId
    private val firstResponses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun recordFirst(kind: String, bytes: Int, startedNs: Long) {
        if (firstResponses.add(kind)) android.util.Log.i("PitwallCast", "CAST_RELAY_FIRST_RESPONSE id=$relayId route=ARCHIVE kind=$kind bytes=$bytes elapsedMs=${(System.nanoTime()-relayStartedNs)/1_000_000L} requestMs=${(System.nanoTime()-startedNs)/1_000_000L}")
    }
    // Rewritten playlists contain local names only. Publish them once,
    // retaining immutable bytes until the final socket reader exits.
    private val playlists = RelayResourceStore(34L * 1024 * 1024, 19, 4)
    @Volatile private var resources: Map<String, Uri> = emptyMap()
    @Volatile private var metadataReady = false
    private val activeSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val socketAdmissionLock=Any()
    internal fun hasAdmittedSocket(remotePort:Int):Boolean=synchronized(socketAdmissionLock){
        activeSockets.any{it.port==remotePort&&!it.isClosed}
    }
    private val selectedAudio = session.audioUris[programmeLabel]
        ?: session.audioUri.takeIf { programmeLabel == session.clockLabel }
    private data class AudioInit(val uri: Uri, val scope: Any, val expiresAtMs: Long, val lease: HeapFragmentLease)
    private data class AudioManifest(val bytes: ByteArray, val resources: Map<String, Uri>, val init: AudioInit?)
    private var preparedAudioInit: AudioInit? = null // publicationLock

    private fun acquireAudioInit(uri: Uri): HeapFragmentLease? = synchronized(publicationLock) {
        val prepared = preparedAudioInit ?: return@synchronized null
        if (stopped.get() || uri != prepared.uri) return@synchronized null
        if (!PlanRProduction.reuse || prepared.expiresAtMs <= SystemClock.elapsedRealtime() ||
            prepared.scope != metadataScope()) {
            preparedAudioInit = null
            prepared.lease.close()
            return@synchronized null
        }
        prepared.lease.retain()
    }

    private data class CaptionTrack(val index: Int, val masterTag: String, val segments: List<Uri>)
    @Volatile private var captions: List<CaptionTrack> = emptyList()
    init { accepting.execute {
        while (!stopped.get()) {
            val socket = try { server.accept() } catch (_: IOException) { break }
            val admitted=synchronized(socketAdmissionLock){
                if(stopped.get()||(peer!=null&&socket.inetAddress!=peer)||activeSockets.size>=12)false
                else {activeSockets.add(socket);true}
            }
            if(!admitted){runCatching{socket.close()};continue}
            try{socket.soTimeout=8_000}catch(_:IOException){
                runCatching{socket.close()};synchronized(socketAdmissionLock){activeSockets.remove(socket)};continue
            }
            // Absolute request lifetime includes queue wait and blocked socket writes.
            // Closing this exact socket cannot interrupt an unrelated worker.
            var deadline: java.util.concurrent.ScheduledFuture<*>?=null
            try {
                deadline=deadlines.schedule({ runCatching { socket.close() } },30,java.util.concurrent.TimeUnit.SECONDS)
                val ownedDeadline=checkNotNull(deadline)
                workers.execute {
                    try { socket.use { if(!it.isClosed) runCatching { serve(it) } } }
                    finally { ownedDeadline.cancel(false);synchronized(socketAdmissionLock){activeSockets.remove(socket)} }
                }
            } catch (_: RuntimeException) {
                deadline?.cancel(false);runCatching { socket.close() };synchronized(socketAdmissionLock){activeSockets.remove(socket)}
            }
        }
    } }

    private fun serve(socket: Socket) {
        val requestStartedNs = System.nanoTime()
        val input = BufferedInputStream(socket.getInputStream())
        fun line(): String {
            val out = ByteArrayOutputStream()
            while (out.size() < 4096) {
                val c = input.read(); if (c == -1 || c == 10) break
                if (c != 13) out.write(c)
            }
            require(out.size() < 4096)
            return out.toString("US-ASCII")
        }
        val request = line().split(' ')
        if (request.size != 3 || request[2] !in setOf("HTTP/1.0", "HTTP/1.1")) return
        val headers = mutableMapOf<String, String>()
        var total = 0
        while (true) {
            val l = line(); if (l.isEmpty()) break
            total += l.length; require(total < 16_384)
            val at = l.indexOf(':')
            if (at > 0) {
                val key = l.take(at).lowercase()
                if (key == "range") require(key !in headers) { "Repeated range" }
                headers[key] = l.substring(at + 1).trim()
            }
        }
        var responseStarted = false
        fun replyHeaders(status: Int, mime: String, length: Int, extra: String = ""): java.io.OutputStream {
            val phrase = when (status) { 200 -> "OK"; 204 -> "No Content"; 206 -> "Partial Content"; 416 -> "Range Not Satisfiable"; 403 -> "Forbidden"; 404 -> "Not Found"; 429 -> "Too Many Requests"; else -> "Bad Request" }
            check(!stopped.get())
            val output = socket.getOutputStream()
            responseStarted = true
            output.write(("HTTP/1.1 $status $phrase\r\nContent-Type: $mime\r\nContent-Length: $length\r\n" +
                "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n" +
                "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Range, Content-Type, Accept\r\nAccess-Control-Allow-Private-Network: true\r\n" +
                "Access-Control-Expose-Headers: Accept-Ranges, Content-Length, Content-Range\r\n" +
                "Connection: close\r\n$extra\r\n").toByteArray())
            return output
        }
        fun reply(status: Int, mime: String, body: ByteArray, extra: String = "") {
            val output = replyHeaders(status, mime, body.size, extra)
            if (request[0] != "HEAD") output.write(body)
            output.flush()
            if (status == 200 && request[0] == "GET" && mime == HLS) recordFirst("PLAYLIST", body.size, requestStartedNs)
        }
        fun replyVideo(body: ArchiveFragmentLease, group: Int = -1, endUs: Long = -1L,
                       owner: HevcArchiveVodSession = session) {
            body.use { lease ->
                val range = headers["range"]
                val selected = RelayHttpRange.parse(range, lease.size)
                if (selected == null) {
                    reply(416, "text/plain", ByteArray(0), "Content-Range: bytes */${lease.size}\r\n")
                    return
                }
                val extra = "Accept-Ranges: bytes\r\n" + if (range == null) ""
                    else "Content-Range: bytes ${selected.start}-${selected.end}/${lease.size}\r\n"
                val complete = group >= 0 && request[0] == "GET" && selected.length == lease.size
                val verified = if (complete) owner.verifiedParentEndUs(group, lease) else null
                val attest = verified != null && range == null && scheme == "https" && owner === session &&
                    app.grandvisor.DiagnosticLogs.recording
                val indexed = if (attest) owner.relayIndexedPhase(group, lease) else null
                val origins = if (attest) owner.relayOriginReads(group, lease) else emptyList()
                val resource = indexed?.first ?: origins.firstOrNull()?.fragmentId
                val receipt = resource?.let { "$RELAY_VIDEO_RECEIPT_HEADER: $it\r\n" }.orEmpty()
                val output = replyHeaders(if (range == null) 200 else 206, "video/mp4", selected.length, extra + receipt)
                if (request[0] == "GET") lease.writeTo(output, selected.start, selected.length)
                output.flush()
                if (resource != null) synchronized(videoOrigins) {
                    if (resource !in videoOrigins && videoOrigins.size >= 24) videoOrigins.remove(videoOrigins.keys.first())
                    if (origins.isNotEmpty()) videoOrigins[resource] = origins
                }
                if (indexed != null) synchronized(phaseIndex) {
                    if (indexed.first !in phaseIndex && phaseIndex.size >= 64) phaseIndex.remove(phaseIndex.keys.first())
                    phaseIndex[indexed.first] = indexed.second
                }
                if (complete) videoFence.served(group, endUs, verified)
                if (request[0] == "GET") recordFirst(if (request[1].substringBefore('?').endsWith("init.mp4")) "INIT" else "VIDEO", selected.length, requestStartedNs)
            }
        }
        val path = request[1].substringBefore('?')
        if (request[0] == "OPTIONS") {
            if (path.startsWith("/s/$token/")) reply(204, "text/plain", ByteArray(0))
            else reply(404, "text/plain", ByteArray(0))
            return
        }
        if (request[0] !in setOf("GET", "HEAD") || !path.startsWith("/s/$token/")) {
            reply(404, "text/plain", ByteArray(0)); return
        }
        val name = path.removePrefix("/s/$token/")
        if (!metadataReady) { reply(404, "text/plain", ByteArray(0)); return }
        fun replyPlaylist(name: String) {
            val body = playlists.acquire(name)
            if (body == null) { reply(404, "text/plain", ByteArray(0)); return }
            body.use {
                val output = replyHeaders(200, HLS, it.size)
                if (request[0] == "GET") it.writeTo(output, 0, it.size)
                output.flush()
                if (request[0] == "GET") recordFirst("PLAYLIST", it.size, requestStartedNs)
            }
        }
        try {
            when {
                name == "master.m3u8" || name == "video.m3u8" || name == "audio.m3u8" -> replyPlaylist(name)
                name.matches(Regex("cc-[0-9]+[.]m3u8")) -> {
                    val index = name.removePrefix("cc-").removeSuffix(".m3u8").toIntOrNull()
                    val track = captions.firstOrNull { it.index == index }
                    if (track == null) reply(404, "text/plain", ByteArray(0))
                    else replyPlaylist(name)
                }
                name.matches(Regex("cc-[0-9]+-[0-9]+[.]vtt")) -> {
                    val ids = name.removePrefix("cc-").removeSuffix(".vtt").split('-')
                    val track = captions.firstOrNull { it.index == ids[0].toIntOrNull() }
                    val uri = ids[1].toIntOrNull()?.let { track?.segments?.getOrNull(it) }
                    if (uri == null) reply(404, "text/plain", ByteArray(0))
                    else {
                        val bytes = reader.read(uri, MAX_CAPTION_BYTES).bytes
                        try {
                            require(ClearCaptionPlaylist.isWebVtt(bytes)) { "Caption segment is not clear WebVTT" }
                            reply(200, "text/vtt", bytes)
                        } finally { bytes.fill(0) }
                    }
                }
                name == "init.mp4" -> replyVideo(app.grandvisor.tiled.ArchiveFragmentLease.owned(session.initialization()))
                name.matches(Regex("s-\\d+\\.m4s")) -> {
                    val group = name.removePrefix("s-").removeSuffix(".m4s").toInt()
                    val endUs = requireNotNull(session.probeGroupStartUs(group)) +
                        requireNotNull(session.probeGroupDurationUs(group))
                    val generation = videoFence.admit(group, endUs)
                    if (generation == 0L) replyVideo(session.segmentLease(group), group, endUs)
                    else {
                        val selected = checkNotNull(successor)
                        replyVideo(selected.segment(group), group, endUs, selected.session)
                    }
                }
                name.startsWith("a-") -> {
                    val uri = resources[name]
                    if (uri == null) { reply(404, "text/plain", ByteArray(0)); return }
                    if (headers["range"] == null) acquireAudioInit(uri)?.use { init ->
                        val output = replyHeaders(200, "application/octet-stream", init.size)
                        if (request[0] == "GET") init.writeTo(output, 0, init.size)
                        output.flush()
                        if (request[0] == "GET") recordFirst("AUDIO_INIT_REUSED", init.size, requestStartedNs)
                        return
                    }
                    val range = headers["range"]?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
                    if (headers["range"] != null && range == null) { reply(400, "text/plain", ByteArray(0)); return }
                    val offset = if (range == null) 0L else requireNotNull(range.groupValues[1].toLongOrNull())
                    val length = if (range == null) androidx.media3.common.C.LENGTH_UNSET.toLong() else {
                        val last = requireNotNull(range.groupValues[2].toLongOrNull())
                        require(last >= offset && last - offset < 8L * 1024 * 1024 && last < Long.MAX_VALUE)
                        last - offset + 1
                    }
                    val bytes = reader.read(uri, 8 * 1024 * 1024, offset, length).bytes
                    try {
                        if (range != null) require(bytes.size.toLong() == length)
                        val extra = if (range == null) "" else "Content-Range: bytes $offset-${offset + bytes.size - 1}/*\r\n"
                        reply(if (range == null) 200 else 206, "application/octet-stream", bytes, extra)
                    } finally { bytes.fill(0) }
                }
                else -> reply(404, "text/plain", ByteArray(0))
            }
        } catch (_: Exception) {
            if (!responseStarted) reply(400, "text/plain", "Receiver media is unavailable or incompatible".toByteArray())
        }
    }

    /** Validate protection before exposing a link. No key URI or F1 credential is ever relayed. */
    suspend fun validateAudio() = withContext(Dispatchers.IO) {
        synchronized(publicationLock) {
            check(!stopped.get())
            if (metadataReady) return@withContext
        }
        var audioManifest: AudioManifest? = null
        val prepared = linkedMapOf<String, ByteArray>()
        var transferred = false
        try {
            // Keep programme validation and the single caption worker independent.
            // The scope joins both workers before unpublished buffers are cleared.
            val verified = coroutineScope {
                val audio = async { runInterruptible { audioManifest = prepareAudioManifest() } }
                val captions = async { runInterruptible { prepareCaptions(prepared) } }
                audio.await()
                captions.await()
            }
            val audio = checkNotNull(audioManifest)
            // Exact finite archive with immutable session configuration.
            // Publish alongside the validated commentary/caption resources,
            // keeping socket leases and zeroization identical to audio.
            prepared["master.m3u8"] = ("#EXTM3U\n#EXT-X-VERSION:7\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Selected audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n" +
                verified.joinToString("") { it.masterTag } +
                "#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"${session.codecString()},mp4a.40.2\",RESOLUTION=${session.width}x${session.height},AUDIO=\"audio\"" +
                (if (verified.isEmpty()) "" else ",SUBTITLES=\"pitwall-cc\"") + "\nvideo.m3u8\n").toByteArray()
            prepared["video.m3u8"] = runInterruptible { session.hlsPlaylist().toByteArray() }
            synchronized(publicationLock) {
                ensureActive()
                check(!stopped.get())
                if (metadataReady) return@withContext
                playlists.publish(prepared + ("audio.m3u8" to audio.bytes))
                transferred = true
                preparedAudioInit = audio.init
                resources = audio.resources
                captions = verified
                metadataReady = true
            }
        } finally {
            if (!transferred) {
                audioManifest?.bytes?.fill(0)
                audioManifest?.init?.lease?.close()
                prepared.values.forEach { it.fill(0) }
            }
        }
    }

    private inline fun <T> readSourcePlaylist(uri: Uri, kind: String, parse: (Uri, ByteArray) -> T): T {
        val cached = session.preparedProgrammePlaylist(uri)
        if (cached != null) {
            try {
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallCast",
                    "CAST_ARCHIVE_PLAYLIST_REUSE kind=$kind bytes=${cached.size}")
                return parse(uri, cached)
            } finally { cached.fill(0) }
        }
        val response = reader.read(uri, 2 * 1024 * 1024)
        try { return parse(response.uri, response.bytes) }
        finally { response.bytes.fill(0) }
    }

    private fun prepareCaptions(prepared: MutableMap<String, ByteArray>): List<CaptionTrack> {
        val offers = session.captionSources[programmeLabel]?.renditions.orEmpty().take(16)
        val verified = mutableListOf<CaptionTrack>()
        var remainingSegments = 32_768
        for ((index, offer) in offers.withIndex()) {
            if (stopped.get() || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Caption preparation cancelled")
            try {
                readSourcePlaylist(offer.uri, "CAPTION") { base, bytes ->
                    val playlist = ClearCaptionPlaylist.rewrite(bytes.toString(Charsets.UTF_8), index)
                    require(playlist.sourceUris.size <= remainingSegments)
                    val segments = playlist.sourceUris.map { raw ->
                        androidx.media3.common.util.UriUtil.resolveToUri(base.toString(), raw).also {
                            require((it.scheme == "https" || it.scheme == "http") &&
                                !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null)
                        }
                    }
                    // Confirm the advertised rendition really contains WebVTT.
                    // Every later request also checks its exact header; no key
                    // URI, credentials or unverified binary payload is returned.
                    val sample = reader.read(segments.first(), MAX_CAPTION_BYTES).bytes
                    try { require(ClearCaptionPlaylist.isWebVtt(sample)) }
                    finally { sample.fill(0) }
                    val tag = ClearCaptionPlaylist.masterTag(index, offer.language, offer.label)
                    prepared["cc-$index.m3u8"] = playlist.text.toByteArray(Charsets.UTF_8)
                    verified += CaptionTrack(index, tag, segments)
                    remainingSegments -= segments.size
                }
            } catch (cancelled: java.io.InterruptedIOException) { throw cancelled }
            catch (error: Exception) {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Caption preparation cancelled")
                android.util.Log.w("PitwallCast", "CLEAR_CAPTION_RENDITION_UNAVAILABLE type=${error.javaClass.simpleName}")
            }
        }
        android.util.Log.i("PitwallCast", "CLEAR_CAPTION_RELAY verified=${verified.size} declared=${offers.size}")
        return verified.toList()
    }
    private fun prepareAudioManifest(): AudioManifest {
        val uri = requireNotNull(selectedAudio) { "No native audio rendition" }
        val preparedResources = linkedMapOf<String, Uri>()
        return readSourcePlaylist(uri, "AUDIO") { base, bytes ->
            val text = bytes.toString(Charsets.UTF_8)
            require(text.startsWith("#EXTM3U") && text.contains("#EXT-X-ENDLIST"))
            require(text.lineSequence().none { it.startsWith("#EXT-X-KEY:") && it.trim() != "#EXT-X-KEY:METHOD=NONE" } &&
                !text.contains("#EXT-X-SESSION-KEY")) { "Protected audio needs a protected receiver" }
            fun local(value: String): String {
                val resolved = androidx.media3.common.util.UriUtil.resolveToUri(base.toString(), value)
                val id = "a-" + MessageDigest.getInstance("SHA-256").digest(resolved.toString().toByteArray()).take(12).joinToString("") { "%02x".format(it) }
                preparedResources[id] = resolved
                return id
            }
            val safeTags = listOf("#EXTM3U", "#EXT-X-VERSION:", "#EXT-X-TARGETDURATION:", "#EXT-X-MEDIA-SEQUENCE:",
                "#EXT-X-DISCONTINUITY-SEQUENCE:", "#EXT-X-PLAYLIST-TYPE:", "#EXT-X-PROGRAM-DATE-TIME:",
                "#EXT-X-BYTERANGE:", "#EXT-X-MAP:", "#EXTINF:", "#EXT-X-ENDLIST", "#EXT-X-DISCONTINUITY")
            val rewritten = text.lineSequence().filter { !it.startsWith('#') || safeTags.any(it::startsWith) }.joinToString("\n") { line ->
                if (line.isNotBlank() && !line.startsWith('#')) local(line.trim())
                else Regex("URI=\"([^\"]+)\"").replace(line) { "URI=\"${local(it.groupValues[1])}\"" }
            }.toByteArray()
            try {
                val maps = text.lineSequence().filter { it.startsWith("#EXT-X-MAP:") }
                val uriAttribute = Regex("URI=\"([^\"]+)\"")
                val first = maps.firstNotNullOfOrNull { line ->
                    uriAttribute.find(line)?.let { line to it.groupValues[1] }
                }
                val init = first?.let { (line, value) ->
                    val origin = androidx.media3.common.util.UriUtil.resolveToUri(base.toString(), value)
                    validateAudioInit(origin, maps.take(2).count() == 1 && !line.contains("BYTERANGE", ignoreCase = true))
                }
                AudioManifest(rewritten, preparedResources, init)
            } catch (failure: Throwable) {
                rewritten.fill(0)
                throw failure
            }
        }
    }

    private fun validateAudioInit(uri: Uri, standalone: Boolean): AudioInit? {
        val scope = if (standalone && uri.scheme == "https" && PlanRProduction.reuse) metadataScope() else null
        val response = reader.read(uri, 2 * 1024 * 1024, cacheMetadata = scope != null)
        var retained = false
        try {
            val report = app.grandvisor.tiled.CmafBoxInspector.inspect(response.bytes)
            require(report.initializationSegmentPresent && report.errors.isEmpty() && report.tracks.isNotEmpty() && report.tracks.none { it.encrypted }) {
                "Audio initialization is incompatible with the clear receiver"
            }
            val track = report.tracks.singleOrNull()
            if (scope == null || scope != metadataScope() || response.uri != uri ||
                response.metadataExpiresAtMs <= SystemClock.elapsedRealtime() || response.bytes.size > MAX_PREPARED_AUDIO_INIT_BYTES ||
                track?.handler != "soun" || track.sampleEntry != "mp4a" || track.sampleDescriptionCount != 1 ||
                report.topLevelBoxes != listOf("ftyp", "moov")) return null
            return AudioInit(uri, scope, response.metadataExpiresAtMs, HeapFragmentLease.take(response.bytes)).also { retained = true }
        } finally { if (!retained) response.bytes.fill(0) }
    }

    override fun close() {
        synchronized(publicationLock) {
            if (!stopped.compareAndSet(false, true)) return
        }
        val steps = app.grandvisor.scene.SceneReleaseSteps { step, error ->
            releaseFailed = true
            android.util.Log.w("PitwallCast", "ARCHIVE_RELAY_RELEASE_FAILED step=$step type=${error.javaClass.simpleName}")
        }
        steps.run("server") { server.close() }
        // Once stopped is set, the admission lock excludes later registration.
        // Snapshot before closing: weakly consistent iteration plus clear can
        // otherwise lose a socket during accept/worker retirement.
        val admitted=synchronized(socketAdmissionLock){activeSockets.toList()}
        admitted.forEach { socket -> steps.run("admitted-socket") { socket.close() } }
        synchronized(socketAdmissionLock){activeSockets.removeAll(admitted.toSet())}
        steps.run("acceptor") { accepting.shutdownNow() }
        steps.run("workers") { workers.shutdownNow() }
        steps.run("deadlines") { deadlines.shutdownNow() }
        steps.run("successor-lease") { successor?.close() }
        steps.run("archive-lease") { lease.close() }
        synchronized(publicationLock) {
            metadataReady = false
            resources = emptyMap()
            captions = emptyList()
            steps.run("audio-init-lease") { preparedAudioInit?.lease?.close() }
            preparedAudioInit = null
            steps.run("playlist-leases") { playlists.close() }
        }
        releaseCompleted.complete(Unit)
    }
    companion object {
        private const val HLS = "application/vnd.apple.mpegurl"
        private const val MAX_CAPTION_BYTES = 1024 * 1024
        private const val MAX_PREPARED_AUDIO_INIT_BYTES = 256 * 1024
    }
}
