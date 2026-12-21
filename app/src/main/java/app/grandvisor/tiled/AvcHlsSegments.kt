package app.grandvisor.tiled

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import app.grandvisor.cast.readJoinedAudio

/** Worker-owned clear, video-only fMP4 inputs. The owner supplies the current
 * authorized reader, playlist snapshots and epoch predicate. No disk staging.
 * Release the worker in a finally block even when the sequence is abandoned. */
internal class AvcHlsSegments(
    private val reader: CmafHttpReader,
    private val byteBudget: Long,
    private val ahead: Boolean = false,
    private val active: () -> Boolean
) : AutoCloseable {
    class Choice(val camera: Int, val playlist: HlsMediaPlaylist, val size: Pair<Int, Int>? = null)
    private class MapKey(val owner: HlsMediaPlaylist, val camera: Int, val uri: Uri, val offset: Long, val length: Long) {
        fun matches(other: MapKey) = owner === other.owner && camera == other.camera && uri == other.uri &&
            offset == other.offset && length == other.length
    }
    private class Init(val key: MapKey, val bytes: CmafHttpReader.Response, val report: CmafBoxInspector.Report)
    private val maps = mutableMapOf<Int, Init>()
    private val media = mutableListOf<CmafHttpReader.Response>()
    private val sources = mutableListOf<MediaExtractor>()
    private class Prepared(val choices: List<Choice>, val bodies: List<CmafHttpReader.Response>)
    private val executor = if (ahead) java.util.concurrent.Executors.newSingleThreadExecutor() else null
    private val next = executor?.let { pool ->
        AvcNextSegment<Long, Prepared>(pool) { it.bodies.forEach(::wipe) }
    }
    private var held = 0L
    private var used = false
    @Volatile private var closed = false

    private fun read(uri: Uri, segment: HlsMediaPlaylist.Segment, cap: Int): CmafHttpReader.Response {
        check(!closed && active())
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
        val limit = minOf(byteBudget - held, cap.toLong())
        check(limit > 0)
        val body = reader.read(uri, limit.toInt(), segment.byteRangeOffset, segment.byteRangeLength,
            trackClearMemory = true)
        held += body.bytes.size
        return body
    }

    private fun wipe(body: CmafHttpReader.Response) {
        body.bytes.fill(0)
        body.closeCharge()
    }

    private fun retire(body: CmafHttpReader.Response) {
        held -= body.bytes.size
        wipe(body)
    }

    private fun open(camera: Int, lane: AvcArchiveWindow.Lane, startUs: Long, durationUs: Long, prepared: CmafHttpReader.Response?): AvcArchiveSamples.Lane {
        val segment = lane.segment
        val map = requireNotNull(segment.initializationSegment)
        val key = MapKey(lane.playlist, camera, UriUtil.resolveToUri(lane.playlist.baseUri, map.url),
            map.byteRangeOffset, map.byteRangeLength)
        val init = maps[camera]?.takeIf { it.key.matches(key) } ?: run {
            maps.remove(camera)?.let { retire(it.bytes) }
            val body = read(key.uri, map, F1HlsFeedCapture.MAX_INIT_BYTES)
            try {
                val report = CmafBoxInspector.inspect(body.bytes)
                check(report.errors.isEmpty() && report.fragmented && report.fragments.isEmpty())
                val track = report.tracks.single()
                check(track.handler == "vide" && track.sampleEntry in setOf("avc1", "avc3") &&
                    track.sampleDescriptionCount == 1 && !track.encrypted && track.trackEncryption == null &&
                    track.protectionScheme == null && track.seigSampleGroupDescription == null)
                Init(key, body, report).also { maps[camera] = it }
            } catch (e: Throwable) {
                retire(body)
                throw e
            }
        }
        val body = prepared ?: read(UriUtil.resolveToUri(lane.playlist.baseUri, segment.url), segment,
            F1HlsFeedCapture.MAX_MEDIA_BYTES).also { media.add(it) }
        check(active())
        val report = CmafBoxInspector.inspect(body.bytes, init.report)
        val pts = firstPtsUs(report, init.report.tracks.single(), durationUs)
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
            val bodies = ArrayList<CmafHttpReader.Response>()
            var remaining = allowance
            try {
                for (lane in forecast.lanes) {
                    check(active() && !closed && remaining > 0)
                    val segment = lane.segment
                    val uri = UriUtil.resolveToUri(lane.playlist.baseUri, segment.url)
                    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
                    val result = reader.read(uri, minOf(remaining, F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong()).toInt(),
                        segment.byteRangeOffset, segment.byteRangeLength, trackClearMemory = true)
                    bodies.add(result)
                    remaining -= result.bytes.size
                }
                Prepared(selected, bodies)
            } catch (e: Throwable) {
                bodies.forEach(::wipe)
                throw e
            }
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
                require(ids == null || cameras == ids)
                val programme = selected.first().playlist.startTimeUs
                require(origin == null || programme == origin)
                val window = AvcArchiveWindow.locate(selected.map { it.playlist }, cursor)
                require(window.status == AvcArchiveWindow.Status.ALIGNED &&
                    (ids == null || cursor == window.startUs))
                ids = cameras
                origin = programme
                val inputs = window.lanes.mapIndexed { i, lane ->
                    open(cameras[i], lane, window.startUs, window.endUs - window.startUs, prepared?.bodies?.get(i)).also { input ->
                        selected[i].size?.let { (w, h) ->
                            val format = input.source.getTrackFormat(input.track)
                            require(format.getInteger(MediaFormat.KEY_WIDTH) == w &&
                                format.getInteger(MediaFormat.KEY_HEIGHT) == h)
                        }
                    }
                }
                if (window.endUs < stopUs) prepareNext(window.endUs, select)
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
