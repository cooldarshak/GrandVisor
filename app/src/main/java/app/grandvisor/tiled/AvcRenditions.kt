package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.VideoQuality

/** One authorized camera in one playback epoch. A resolution is never a source identity. */
internal class AvcRenditions(
    val camera: Int, private val master: HlsMultivariantPlaylist,
    private val initial: HlsMediaPlaylist, val original: Size, private val initialRequest: VideoQuality,
    cadenceUs: Long, private val now: () -> Long = android.os.SystemClock::elapsedRealtime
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
            (format.frameRate < 0 || format.frameRate * cadenceUs == 1_000_000f)
    }
    private val offers = master.variants.filter { compatible(it, cadenceUs) }.map { variant ->
        val f = variant.format
        Offer(variant.url, Size(f.width, f.height, maxOf(f.peakBitrate, f.averageBitrate)))
    }.sortedWith(compareByDescending<Offer> { it.size.height }.thenByDescending { it.size.width }
        .thenByDescending { it.size.rate })
    private val initialChoice = AvcHlsSegments.Choice(camera, initial, original.width to original.height)
    private class Cached(val offer: Offer, val choice: AvcHlsSegments.Choice, val expires: Long)
    private var usingCached = false
    private var cached: Cached? = null
    private var failed: Offer? = null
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

    private fun restoreInitial(): AvcHlsSegments.Choice {
        failed = null
        usingCached = false
        return initialChoice
    }

    fun select(request: VideoQuality, limit: Size, freshness: () -> Long = { 0L },
               active: () -> Boolean = { true }, load: (Uri) -> HlsMediaPlaylist): AvcHlsSegments.Choice {
        check(active() && !Thread.currentThread().isInterrupted)
        // AUTO restores the measured starting rendition for an AUTO session.
        if (request == initialRequest) return restoreInitial()
        val target = offers.firstOrNull {
            it.size.fits(limit) && it.size.width <= request.maxWidth && it.size.height <= request.maxHeight
        } ?: return incumbent(limit)
        if (target.url.toString() == initial.baseUri) return restoreInitial()
        val prior = cached
        if (prior != null && prior.offer == target && now() < prior.expires) {
            usingCached = true
            return prior.choice
        }
        if (target == failed && now() < retryAt) return incumbent(limit)
        val playlist = try {
            load(target.url).also { candidate ->
                require(candidate.baseUri == target.url.toString() && candidate.startTimeUs == initial.startTimeUs &&
                    candidate.durationUs == initial.durationUs && candidate.segments.size == initial.segments.size &&
                    candidate.tags.none { it.startsWith("#EXT-X-SESSION-KEY:") ||
                        it.startsWith("#EXT-X-KEY:") && it != "#EXT-X-KEY:METHOD=NONE" })
                AvcManifestBootstrap.validate(candidate, active)
                require(candidate.segments.indices.all {
                    candidate.segments[it].durationUs == initial.segments[it].durationUs
                })
            }
        } catch (e: Exception) {
            if (!active() || Thread.currentThread().isInterrupted ||
                generateSequence<Throwable>(e) { it.cause }.take(16).any {
                    it is InterruptedException || it is java.util.concurrent.CancellationException ||
                        it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException
                }) throw e
            failed = target
            // Do not hammer an unavailable variant on every segment. Permanent
            // HTTP, parsing and entitlement errors cannot be retried automatically.
            retryAt = if (e is java.io.IOException && !CaptureFailure.from(e).retryable) Long.MAX_VALUE
                else now() + 5_000L
            return incumbent(limit)
        }
        check(active() && !Thread.currentThread().isInterrupted)
        failed = null
        val current = AvcHlsSegments.Choice(camera, playlist, target.size.width to target.size.height)
        cached = freshness().takeIf { it > now() }?.let { Cached(target, current, it) }
        usingCached = cached != null
        return current
    }

    fun resolve(request: VideoQuality, limit: Size, reader: CmafHttpReader, active: () -> Boolean): AvcHlsSegments.Choice {
        var deadline = 0L
        return select(request, limit, { deadline }, active) { url ->
            val body = reader.read(DataSpec(url), F1HlsFeedCapture.MAX_MANIFEST_BYTES,
                verifyEnd = true, trackClearMemory = true, cacheMetadata = true)
            try {
                check(active() && body.uri == url)
                deadline = body.metadataExpiresAtMs
                HlsPlaylistParser(master, null).parse(body.uri, body.bytes.inputStream()) as HlsMediaPlaylist
            } finally {
                body.bytes.fill(0)
                body.closeCharge()
            }
        }
    }

    companion object {
        // Try the widest advertised operating range first. Never require spare
        // upgrade capacity merely to play the currently selected cameras.
        fun envelopes(lanes: List<AvcRenditions>): List<List<Size>> =
            (lanes.flatMap { it.sizes() }.map { it.height }.distinct().sortedDescending().map { height ->
                lanes.map { lane -> lane.sizes().filter { it.height <= height }.fold(lane.original, Size::include) }
            } + listOf(lanes.map { it.original })).distinct()
    }
}
