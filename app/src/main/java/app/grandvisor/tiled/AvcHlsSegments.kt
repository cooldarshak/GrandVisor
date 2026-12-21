package app.grandvisor.tiled

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import app.grandvisor.A4SwitchTiming
import app.grandvisor.cast.readJoinedAudio

/** Worker-owned clear, video-only fMP4 inputs. The owner supplies the current
 * authorized reader, playlist snapshots and epoch predicate. No disk staging.
 * Release the worker in a finally block even when the sequence is abandoned. */
internal class AvcHlsSegments(
    private val reader: CmafHttpReader,
    byteBudget: Long,
    private val ahead: Boolean = false,
    private val timing: ((Int, Long, Int) -> Unit)? = null,
    private val switchTiming: A4SwitchTiming? = null,
    private val finiteReuse: FiniteArchiveMetadataReuse.Scope? = null,
    private val networkScope: () -> Any? = { null },
    private val active: () -> Boolean
) : AutoCloseable {
    private var byteBudget = byteBudget
    // Set on the media worker before the first lookahead. Only an admitted
    // rendition envelope can raise the original transfer allowance.
    fun boundReads(bytes: Long) {
        require(bytes >= held)
        byteBudget = bytes
    }

    class Choice(val camera: Int, val playlist: HlsMediaPlaylist, val size: Pair<Int, Int>? = null)
    private class MapKey(val owner: HlsMediaPlaylist, val camera: Int, val uri: Uri, val offset: Long, val length: Long, val network: Any?) {
        fun matches(other: MapKey) = owner === other.owner && camera == other.camera && uri == other.uri &&
            offset == other.offset && length == other.length && network == other.network
    }
    private class Init(val key: MapKey, val bytes: CmafHttpReader.Response, val report: CmafBoxInspector.Report,
                       var validated: (() -> Unit)?)
    private val maps = mutableMapOf<Int, Init>()
    private val media = mutableListOf<CmafHttpReader.Response>()
    private val sources = mutableListOf<MediaExtractor>()
    private class Prepared(val choices: List<Choice>, val bodies: List<CmafHttpReader.Response>)
    private val executor = if (ahead) java.util.concurrent.Executors.newSingleThreadExecutor() else null
    private val downloads = java.util.concurrent.Executors.newFixedThreadPool(2)
    private val next = executor?.let { pool ->
        AvcNextSegment<Long, Prepared>(pool) { it.bodies.forEach(::wipe) }
    }
    private var postponed: (() -> Unit)? = null
    fun enableLookahead() {
        postponed?.invoke()
        postponed = null
    }
    private var held = 0L
    private var used = false
    private var initialWindowOpened = false
    @Volatile private var closed = false

    private fun loadInit(key: MapKey): Init {
        check(!closed && active())
        val uri = key.uri
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
        val limit = minOf(byteBudget - held, F1HlsFeedCapture.MAX_INIT_BYTES.toLong())
        val whole = key.length == androidx.media3.common.C.LENGTH_UNSET.toLong()
        require(limit > 0 && key.offset >= 0 && (whole || key.length in 1..limit))
        val trace = switchTiming?.takeUnless { initialWindowOpened }
        val cache = finiteReuse?.takeIf { key.owner.hasEndTag && key.network != null }
        val request = FiniteArchiveMetadataReuse.InitKey(uri.toString(), key.offset, key.length)
        val hit = cache?.initializationHit(request, networkScope = key.network, requireNetworkScope = true)
        val body = if (hit == null) {
            reader.read(uri, limit.toInt(), key.offset, key.length, trackClearMemory = true,
                cacheMetadata = cache != null, switchRead = trace?.Read(A4SwitchTiming.Role.INIT, lane = key.camera))
        } else {
            // A cache hit owns a private copy with the same charge and wipe
            // lifetime as a download. It cannot originate another deadline.
            val charge = CmafHttpReader.ReadCharge()
            try {
                charge.add(hit.bytes.size)
                check(hit.bytes.size.toLong() in 1..limit && (whole || hit.bytes.size.toLong() == key.length))
                check(networkScope() == key.network)
                CmafHttpReader.Response(uri, hit.bytes, 0L, 0L, charge, 0L, ArchiveResponseFreshness.Outcome.NOT_REQUESTED)
            } catch (failure: Throwable) {
                hit.bytes.fill(0)
                charge.close()
                throw failure
            }
        }
        held += body.bytes.size
        try {
            check(active() && !closed)
            val report = CmafBoxInspector.inspect(body.bytes)
            check(report.errors.isEmpty() && report.initializationSegmentPresent && report.fragmented && report.fragments.isEmpty())
            val track = report.tracks.single()
            check(track.handler == "vide" && track.sampleEntry in setOf("avc1", "avc3") &&
                track.sampleDescriptionCount == 1 && !track.encrypted && track.trackEncryption == null &&
                track.protectionScheme == null && track.seigSampleGroupDescription == null)
            return Init(key, body, report) {
                if (cache != null && body.uri == uri && key.network == networkScope() && !closed && active()) {
                    if (hit != null) {
                        hit.confirmValidated(key.network)
                        trace?.metadataHit(A4SwitchTiming.Role.INIT)
                    } else {
                        val deadline = body.metadataExpiresAtMs
                        if (deadline > 0L) cache.rememberInitUntil(request, body.bytes, deadline, networkScope = key.network)
                    }
                }
            }
        } catch (failure: Throwable) {
            retire(body)
            throw failure
        }
    }

    private fun wipe(body: CmafHttpReader.Response) {
        body.bytes.fill(0)
        body.closeCharge()
    }

    private fun retire(body: CmafHttpReader.Response) {
        held -= body.bytes.size
        wipe(body)
    }

    private fun open(camera: Int, lane: AvcArchiveWindow.Lane, startUs: Long, durationUs: Long, prepared: CmafHttpReader.Response): AvcArchiveSamples.Lane {
        val segment = lane.segment
        val map = requireNotNull(segment.initializationSegment)
        val key = MapKey(lane.playlist, camera, UriUtil.resolveToUri(lane.playlist.baseUri, map.url),
            map.byteRangeOffset, map.byteRangeLength, if (finiteReuse != null) networkScope() else null)
        val init = maps[camera]?.takeIf { it.key.matches(key) } ?: run {
            maps.remove(camera)?.let { retire(it.bytes) }
            loadInit(key).also { maps[camera] = it }
        }
        val body = prepared
        check(active())
        val report = CmafBoxInspector.inspect(body.bytes, init.report)
        val pts = firstPtsUs(report, init.report.tracks.single(), durationUs)
        timing?.let { observe ->
            val (cadence, count) = AvcFragmentTiming.measure(report.fragments.single())
            observe(camera, cadence, count)
        }
        val source = MediaExtractor()
        sources.add(source)
        source.setDataSource(object : MediaDataSource() {
            override fun getSize() = init.bytes.bytes.size.toLong() + body.bytes.size
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                readJoinedAudio(init.bytes.bytes, body.bytes, position, buffer, offset, size)
            override fun close() = Unit
        })
        check(source.trackCount == 1 && source.drmInitData == null &&
            source.getTrackFormat(0).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC)
        source.selectTrack(0)
        // Android may apply an edit list. Only accept the verified coded
        // presentation origin or a zero-based segment, never a guessed offset.
        val origin = source.sampleTime
        check(origin == pts || origin == 0L)
        return AvcArchiveSamples.Lane(camera, source, 0, Math.subtractExact(startUs, origin))
    }

    private fun prepareNext(start: Long, select: (Long) -> List<Choice>) {
        val pending = next ?: return
        val allowance = byteBudget - maps.values.sumOf { it.bytes.bytes.size.toLong() }
        pending.schedule(start) {
            // The next interval owns one immutable quality snapshot. Selection
            // runs on the producer while the decoder presents the current interval.
            check(active() && !closed)
            val selected = select(start).toList()
            val forecast = AvcArchiveWindow.locate(selected.map { it.playlist }, start)
            require(forecast.status == AvcArchiveWindow.Status.ALIGNED && forecast.startUs == start)
            Prepared(selected, fetch(forecast.lanes, allowance))
        }
    }

    // Reserve the maximum possible response for each concurrent lane. A narrow
    // budget falls back to serial reads and recovers unused space after each wave.
    private fun fetch(lanes: List<AvcArchiveWindow.Lane>, allowance: Long, tracedCameras: List<Int>? = null): List<CmafHttpReader.Response> {
        val completed = arrayOfNulls<CmafHttpReader.Response>(lanes.size)
        var remaining = allowance
        var index = 0
        try {
            while (index < lanes.size) {
                check(active() && !closed && remaining > 0)
                val plans = ArrayList<Pair<Int, Int>>()
                var free = remaining
                while (index < lanes.size && plans.size < 2 && free > 0) {
                    val length = lanes[index].segment.byteRangeLength
                    val maximum = F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong()
                    val cap = if (length > 0L) minOf(maximum, length) else maximum
                    if (cap > free && plans.isNotEmpty()) break
                    val reserved = minOf(cap, free)
                    plans.add(index++ to reserved.toInt())
                    free -= reserved
                }
                val submitted = ArrayList<java.util.concurrent.CompletableFuture<Void>>(plans.size)
                try {
                    for ((i, cap) in plans) {
                        submitted.add(java.util.concurrent.CompletableFuture.runAsync({
                            check(active() && !closed)
                            val lane = lanes[i]
                            val segment = lane.segment
                            val uri = UriUtil.resolveToUri(lane.playlist.baseUri, segment.url)
                            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
                            completed[i] = reader.read(uri, cap, segment.byteRangeOffset,
                                segment.byteRangeLength, trackClearMemory = true,
                                switchRead = tracedCameras?.let {
                                    switchTiming?.Read(A4SwitchTiming.Role.VIDEO, lane = it[i])
                                })
                        }, downloads))
                    }
                } finally {
                    // Join even on interrupt or rejected submission. No writer
                    // may outlive the group that wipes its response.
                    java.util.concurrent.CompletableFuture.allOf(*submitted.toTypedArray()).join()
                }
                for ((i, _) in plans) remaining -= checkNotNull(completed[i]).bytes.size
            }
            check(active() && !closed)
            return completed.requireNoNulls().asList()
        } catch (failure: Throwable) {
            completed.forEach { it?.let(::wipe) }
            throw failure
        }
    }

    /** A new rendition may be selected at each shared segment boundary.
     * Never continue a previously opened decoder across a changed timebase. */
    fun groups(positionUs: Long, stopUs: Long, select: (Long) -> List<Choice>) = sequence {
        require(positionUs in 0 until stopUs)
        check(!used && !closed)
        used = true
        var cursor = positionUs
        var ids: List<Int>? = null
        var origin: Long? = null
        while (cursor < stopUs) {
            check(active() && !closed)
            try {
                val prepared = next?.take(cursor, active)
                if (prepared != null) {
                    media.addAll(prepared.bodies)
                    held += prepared.bodies.sumOf { it.bytes.size.toLong() }
                    check(held <= byteBudget)
                }
                val selected = prepared?.choices ?: select(cursor)
                val cameras = selected.map { it.camera }
                require(cameras.size in 2..8 && cameras.distinct().size == cameras.size)
                val previous = ids
                if (previous != null && cameras != previous) {
                    require(cameras.first() == previous.first() && cameras.size < previous.size &&
                        previous.filter { it in cameras } == cameras)
                    for (id in previous) if (id !in cameras) maps.remove(id)?.let { retire(it.bytes) }
                }
                val programme = selected.first().playlist.startTimeUs
                require(origin == null || programme == origin)
                val window = AvcArchiveWindow.locate(selected.map { it.playlist }, cursor)
                require(window.status == AvcArchiveWindow.Status.ALIGNED &&
                    (ids == null || cursor == window.startUs))
                ids = cameras
                origin = programme
                val bodies = prepared?.bodies ?: fetch(window.lanes, byteBudget - held, cameras.takeUnless { initialWindowOpened }).also { batch ->
                    media.addAll(batch)
                    held += batch.sumOf { it.bytes.size.toLong() }
                }
                val inputs = window.lanes.mapIndexed { i, lane ->
                    open(cameras[i], lane, window.startUs, window.endUs - window.startUs, bodies[i]).also { input ->
                        selected[i].size?.let { (w, h) ->
                            val format = input.source.getTrackFormat(input.track)
                            require(format.getInteger(MediaFormat.KEY_WIDTH) == w &&
                                format.getInteger(MediaFormat.KEY_HEIGHT) == h)
                        }
                    }
                }
                // Publish only after every lane passed fragment, extractor
                // and selected dimension checks for this exact playlist owner.
                for (choice in selected) {
                    val init = maps.getValue(choice.camera)
                    check(init.key.owner === choice.playlist)
                    init.validated?.invoke()
                    init.validated = null
                }
                initialWindowOpened = true
                if (window.endUs < stopUs) {
                    if (timing != null && cursor == positionUs) postponed = { prepareNext(window.endUs, select) }
                    else prepareNext(window.endUs, select)
                }
                do {
                    check(active() && !closed)
                    val before = inputs.first().source.sampleTime
                    yield(inputs)
                    check(inputs.first().source.sampleTime != before)
                } while (inputs.all { it.source.sampleTrackIndex >= 0 })
                check(inputs.all { it.source.sampleTrackIndex == -1 })
                cursor = window.endUs
            } finally {
                releaseSegment()
            }
        }
    }.constrainOnce()

    private fun releaseSegment() {
        var failure: Exception? = null
        try {
            while (sources.isNotEmpty()) {
                try { sources.removeAt(sources.lastIndex).release() }
                catch (e: Exception) {
                    if (failure == null) failure = e else failure.addSuppressed(e)
                }
            }
            if (failure != null) throw failure
        } finally {
            media.forEach(::retire)
            media.clear()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        next?.close()
        executor?.shutdownNow()
        downloads.shutdown()
        try { releaseSegment() } finally {
            maps.values.forEach { retire(it.bytes) }
            maps.clear()
        }
    }

    companion object {
        internal fun firstPtsUs(report: CmafBoxInspector.Report, track: CmafBoxInspector.TrackMetadata,
                                durationUs: Long): Long {
            require(!report.initializationSegmentPresent && report.errors.isEmpty())
            val fragment = report.fragments.single()
            require(fragment.trackId == track.trackId && fragment.timingComplete &&
                !fragment.sampleEncryptionBoxPresent && !fragment.sampleAuxiliarySizesPresent &&
                !fragment.sampleAuxiliaryOffsetsPresent && !fragment.sampleGroupEncryptionPresent &&
                fragment.sampleDescriptionIndex == 1L && fragment.sampleCount == fragment.sampleTimings.size)
            val scale = requireNotNull(fragment.timescale)
            require(scale > 0 && scale == track.timescale)
            val first = requireNotNull(fragment.sampleTimings.first().presentationTimeTicks)
            val span = requireNotNull(fragment.totalDurationTicks)
            require(first >= 0 && span > 0 && Math.multiplyExact(span, 1_000_000L) ==
                Math.multiplyExact(durationUs, scale))
            val end = Math.addExact(first, span)
            for (sample in fragment.sampleTimings) {
                val at = requireNotNull(sample.presentationTimeTicks)
                require(at in first until end && requireNotNull(sample.durationTicks) in 1..(end - at))
            }
            return Math.addExact(Math.multiplyExact(first / scale, 1_000_000L),
                Math.multiplyExact(first % scale, 1_000_000L) / scale)
        }
    }
}
