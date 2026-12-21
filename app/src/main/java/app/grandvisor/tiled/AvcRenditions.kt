package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.C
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
    private val offers = master.variants.mapNotNull { variant ->
        val base = anchor ?: return@mapNotNull null
        val f = variant.format
        val url = variant.url
        val rate = maxOf(f.peakBitrate, f.averageBitrate)
        val codec = f.codecs?.split(',')?.map { it.trim().lowercase() }?.singleOrNull {
            it.startsWith("avc1.") || it.startsWith("avc3.")
        }
        if (url.scheme != "https" || url.host.isNullOrBlank() || url.userInfo != null ||
            variant.videoGroupId != base.videoGroupId || variant.pathwayId != base.pathwayId ||
            variant.audioGroupId != base.audioGroupId || f.drmInitData != null ||
            f.roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0 || codec == null ||
            codec.substringAfter('.').take(2) !in setOf("42","4d","64") ||
            f.width !in 2..1920 || f.height !in 2..1080 || f.width % 2 != 0 || f.height % 2 != 0 ||
            rate <= 0 || (f.frameRate > 0 && f.frameRate * cadenceUs != 1_000_000f)) null
        else Offer(url, Size(f.width,f.height,rate))
    }
    private val initialChoice = AvcHlsSegments.Choice(camera, initial, original.width to original.height)
    private var expiresAt = 0L
    private var last: Pair<Uri, AvcHlsSegments.Choice>? = null

    fun sizes() = offers.map { it.size } + original

    // Prefer an exact offered height, then the largest authorized size below the cap.
    // AUTO returns to the measured starting rendition if the session began in AUTO.
    fun select(request: VideoQuality, limit: Size, freshness: () -> Long = { 0L }, load: (Uri) -> HlsMediaPlaylist): AvcHlsSegments.Choice {
        if (request == initialRequest) return initialChoice
        val target = offers.filter { it.size.width <= request.maxWidth && it.size.height <= request.maxHeight }
            .maxWithOrNull(compareBy<Offer> { it.size.height }.thenBy { it.size.width }.thenBy { it.size.rate })
            ?: error("No eligible rendition for this camera")
        require(target.size.fits(limit))
        if (target.url.toString() == initial.baseUri) return initialChoice
        last?.takeIf { it.first == target.url && now() < expiresAt }?.let { return it.second }
        val playlist = load(target.url)
        require(playlist.hasEndTag && playlist.hasProgramDateTime && playlist.protectionSchemes == null &&
            playlist.startTimeUs == initial.startTimeUs && playlist.durationUs == initial.durationUs)
        return AvcHlsSegments.Choice(camera, playlist, target.size.width to target.size.height)
            .also {
                expiresAt = freshness()
                last = if (expiresAt > now()) target.url to it else null
            }
    }

    fun resolve(request: VideoQuality, limit: Size, reader: CmafHttpReader, active: () -> Boolean): AvcHlsSegments.Choice {
        check(active())
        var deadline = 0L
        return select(request, limit, { deadline }) { url ->
            check(active())
            val body = reader.read(url, F1HlsFeedCapture.MAX_MANIFEST_BYTES, trackClearMemory = true, cacheMetadata = true)
            try {
                check(active() && body.uri.scheme == "https" && body.uri.userInfo == null)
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
