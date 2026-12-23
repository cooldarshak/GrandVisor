package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import app.grandvisor.VideoQuality

/** One authorized camera in one playback epoch. A resolution is never a source identity. */
internal class AvcRenditions(
    val camera: Int, private val master: HlsMultivariantPlaylist,
    private val initial: HlsMediaPlaylist, val original: Size, private val initialRequest: VideoQuality,
    cadenceUs: Long, private val finiteReuse: FiniteArchiveMetadataReuse.Scope? = null,
    private val networkScope: () -> Any? = { null },
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime
) {
    data class Size(val width: Int, val height: Int, val rate: Int) {
        fun fits(limit: Size) = width <= limit.width && height <= limit.height && rate <= limit.rate
        fun include(other: Size) = Size(maxOf(width,other.width),maxOf(height,other.height),maxOf(rate,other.rate))
    }
    private data class Offer(val url: Uri, val size: Size)
    private val anchor = master.variants.singleOrNull { it.url.toString() == initial.baseUri }
    private fun compatible(variant: HlsMultivariantPlaylist.Variant, cadenceUs: Long): Boolean {
        val base = anchor ?: return false
        val format = variant.format
        return variant.videoGroupId == base.videoGroupId && variant.pathwayId == base.pathwayId &&
            variant.audioGroupId == base.audioGroupId && variant.subtitleGroupId == base.subtitleGroupId &&
            AvcManifestBootstrap.secure(variant.url) && AvcManifestBootstrap.eligible(format, VideoQuality.AUTO) &&
            (format.frameRate < 0 || AvcCadence.matches(AvcCadence.advertised(format.frameRate), cadenceUs))
    }
    private val offers = master.variants.filter { compatible(it, cadenceUs) }.map { variant ->
        val f = variant.format
        Offer(variant.url, Size(f.width, f.height, maxOf(f.peakBitrate, f.averageBitrate)))
    }.sortedWith(compareByDescending<Offer> { it.size.height }.thenByDescending { it.size.width }
        .thenByDescending { it.size.rate })
    val offeredEnvelope: Size = offers.fold(original) { envelope, offer -> envelope.include(offer.size) }
    private val initialChoice = AvcHlsSegments.Choice(camera, initial, original.width to original.height)
    private class Cached(val offer: Offer, val choice: AvcHlsSegments.Choice, val expires: Long)
    private var usingCached = false
    private var cached: Cached? = null
    // The installed finite playlist belongs to the running camera epoch.
    // Re-selecting a different owner still requires an unexpired HTTP entry.
    private var installed = initialChoice
    private var failedUrl: String? = null
    private var retryAt = 0L

    fun sizes() = offers.map { it.size } + original

    // A failed optional request cannot switch the source or extend a playlist lifetime.
    // The starting playlist remains the playback owner throughout this epoch.
    private fun incumbent(limit: Size): AvcHlsSegments.Choice {
        val prior = cached
        if (prior != null && usingCached && prior.offer.size.fits(limit) && now() < prior.expires)
            return prior.choice
        usingCached = false
        return initialChoice
    }

    // Plan on the ordinary lookahead producer. Only the boundary consumer
    // may publish a candidate or a failure. A late optional worker owns no
    // mutable rendition state, even after the next request has been planned.
    class Change(
        val current: () -> Boolean,
        val prepare: (() -> Boolean) -> AvcHlsSegments.Choice,
        val commit: () -> Unit,
        val reject: (Exception) -> Unit
    )

    private fun offerFor(request: VideoQuality, limit: Size, viewportWidth: Int, viewportHeight: Int): Offer? {
        if (request == VideoQuality.AUTO && viewportWidth > 0 && viewportHeight > 0) {
            // The list is largest first. Pick the smallest available offer
            // that covers the window, with the same tie order as bootstrap.
            return offers.lastOrNull { it.size.fits(limit) &&
                (it.size.width >= viewportWidth || it.size.height >= viewportHeight) }
                ?: offers.firstOrNull { it.size.fits(limit) }
        }
        return offers.firstOrNull {
            it.size.fits(limit) && it.size.width <= request.maxWidth && it.size.height <= request.maxHeight
        }
    }

    fun sameAutoTarget(limit: Size, firstWidth: Int, firstHeight: Int, secondWidth: Int, secondHeight: Int): Boolean =
        offerFor(VideoQuality.AUTO, limit, firstWidth, firstHeight)?.url ==
            offerFor(VideoQuality.AUTO, limit, secondWidth, secondHeight)?.url

    private fun propose(request: VideoQuality, limit: Size, active: () -> Boolean, current: () -> Boolean,
                        freshness: () -> Long, load: (Uri) -> HlsMediaPlaylist, playback: Boolean,
                        viewportWidth: Int = 0, viewportHeight: Int = 0): AvcHlsSegments.Choice {
        check(active() && !Thread.currentThread().isInterrupted)
        val base = if (playback) installed else incumbent(limit)
        val viewportAuto = request == VideoQuality.AUTO && viewportWidth > 0 && viewportHeight > 0
        val target = if (request == initialRequest && !viewportAuto) null
            else offerFor(request, limit, viewportWidth, viewportHeight) ?: return base
        val url = target?.url?.toString() ?: initial.baseUri
        val originalRequested = url == initial.baseUri
        if (url == base.playlist.baseUri || (url == failedUrl && now() < retryAt)) return base
        val prior = cached?.takeIf { it.offer == target && now() < it.expires }
        if (prior?.choice === base) return base
        var candidate: Cached? = null
        val change = Change(
            current = {
                val deadline = candidate?.expires ?: 0L
                active() && current() && (deadline <= 0L || now() < deadline)
            },
            prepare = { valid ->
                check(valid() && current() && !Thread.currentThread().isInterrupted)
                if (originalRequested) initialChoice else {
                    val offer = requireNotNull(target)
                    val next = prior ?: run {
                        val playlist = load(offer.url)
                        require(playlist.baseUri == offer.url.toString() && playlist.startTimeUs == initial.startTimeUs &&
                            playlist.durationUs == initial.durationUs && playlist.segments.size == initial.segments.size &&
                            playlist.tags.none { it.startsWith("#EXT-X-SESSION-KEY:") ||
                                it.startsWith("#EXT-X-KEY:") && it != "#EXT-X-KEY:METHOD=NONE" })
                        AvcManifestBootstrap.validate(playlist, valid)
                        require(playlist.segments.indices.all {
                            playlist.segments[it].relativeStartTimeUs == initial.segments[it].relativeStartTimeUs &&
                                playlist.segments[it].durationUs == initial.segments[it].durationUs
                        })
                        val choice = AvcHlsSegments.Choice(camera, playlist, offer.size.width to offer.size.height)
                        Cached(offer, choice, freshness())
                    }
                    candidate = next
                    next.choice
                }
            },
            commit = {
                failedUrl = null
                if (playback) installed = candidate?.choice ?: initialChoice
                usingCached = !originalRequested
                if (!originalRequested) cached = candidate?.takeIf { it.expires > now() }
            },
            reject = { error ->
                failedUrl = url
                val io = generateSequence<Throwable>(error) { it.cause }.take(16)
                    .filterIsInstance<java.io.IOException>().firstOrNull()
                retryAt = if (io != null && !CaptureFailure.from(io).retryable) Long.MAX_VALUE else now() + 5_000L
            }
        )
        return AvcHlsSegments.Choice(camera, base.playlist, base.size, change)
    }

    fun plan(request: VideoQuality, limit: Size, reader: CmafHttpReader,
             active: () -> Boolean, viewportWidth: Int = 0, viewportHeight: Int = 0,
             current: () -> Boolean): AvcHlsSegments.Choice {
        var deadline = 0L
        return propose(request, limit, active, current, { deadline }, { url ->
            readPlaylist(url, reader, speculative = true, active = active) { deadline = it }
        }, playback = true, viewportWidth = viewportWidth, viewportHeight = viewportHeight)
    }

    // Synchronous playlist selection for callers without a playback worker.
    fun select(request: VideoQuality, limit: Size, freshness: () -> Long = { 0L },
               active: () -> Boolean = { true }, load: (Uri) -> HlsMediaPlaylist): AvcHlsSegments.Choice {
        val base = propose(request, limit, active, active, freshness, load, playback = false)
        val change = base.change ?: return base
        val choice = try {
            change.prepare(active)
        } catch (e: Exception) {
            if (!active() || Thread.currentThread().isInterrupted ||
                generateSequence<Throwable>(e) { it.cause }.take(16).any {
                    it is InterruptedException || it is java.util.concurrent.CancellationException ||
                        it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException
                }) throw e
            change.reject(e)
            return incumbent(limit)
        }
        check(active() && !Thread.currentThread().isInterrupted)
        if (!change.current()) return incumbent(limit)
        change.commit()
        return choice
    }

    private fun readPlaylist(url: Uri, reader: CmafHttpReader, speculative: Boolean,
                             active: () -> Boolean, expires: (Long) -> Unit): HlsMediaPlaylist =
        AvcManifestBootstrap.readRendition(reader, url, master, camera, finiteReuse, networkScope, speculative, active, expires)

    fun resolve(request: VideoQuality, limit: Size, reader: CmafHttpReader, active: () -> Boolean): AvcHlsSegments.Choice {
        var deadline = 0L
        return select(request, limit, { deadline }, active) { url ->
            readPlaylist(url, reader, speculative = false, active = active) { deadline = it }
        }
    }

    companion object {
        /** Retain capacity on the largest visible windows when the device
         * cannot afford the highest offered rendition for every camera. */
        fun envelopes(lanes: List<AvcRenditions>, priority: List<Int> = lanes.indices.toList()) = sequence {
            require(priority.size == lanes.size && priority.toSet() == lanes.indices.toSet())
            val sizes = lanes.map { it.sizes() }
            val heights = sizes.flatten().map { it.height }.distinct().sortedDescending()
            fun at(height: Int) = lanes.mapIndexed { i, lane ->
                sizes[i].filter { it.height <= height }.fold(lane.original, Size::include)
            }
            for ((index, height) in heights.withIndex()) {
                val wide = at(height)
                val narrow = at(heights.getOrElse(index + 1) { 0 })
                yield(wide)
                for (keep in priority.size - 1 downTo 1) {
                    val high = priority.take(keep).toSet()
                    yield(lanes.indices.map { if (it in high) wide[it] else narrow[it] })
                }
            }
            yield(lanes.map { it.original })
        }.distinct()
    }
}
