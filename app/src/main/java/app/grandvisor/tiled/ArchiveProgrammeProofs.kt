package app.grandvisor.tiled

import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import java.lang.ref.WeakReference

/**
 * Cache only the result of validating a programme rendition against two
 * exact video playlists. The 8 x 1,302 video samples in the device capture
 * fit the 12k metadata budget. Keeping whole audio and text parses as well
 * displaced three camera playlists. No response, authorization header or
 * strong reference to a parsed graph is held here. Guarded by the cache.
 */
internal class ArchiveProgrammeProofs {
    enum class Kind { AUDIO, REQUIRED_AUDIO, CAPTION }

    class Request(val uri: String, val parent: HlsMultivariantPlaylist,
                  val video: HlsMediaPlaylist, val clock: HlsMediaPlaylist, val kind: Kind)

    private class Evidence(request: Request, val scope: Any, val expires: Long) {
        val uri = request.uri
        val parent = WeakReference(request.parent)
        val video = WeakReference(request.video)
        val clock = WeakReference(request.clock)
        val kind = request.kind
        fun active(now: Long) = expires > now && parent.get() != null && video.get() != null && clock.get() != null
        fun matches(r: Request, network: Any) = scope == network && r.kind == kind && r.uri == uri &&
            parent.get() === r.parent && video.get() === r.video && clock.get() === r.clock
    }

    private val validated = ArrayDeque<Evidence>()
    fun clear() = validated.clear()
    fun contains(request: Request, network: Any, now: Long) =
        validated.any { it.active(now) && it.matches(request,network) }

    fun remember(request: Request, network: Any, now: Long, expires: Long) {
        if (expires <= now) return
        validated.removeAll { !it.active(now) || it.matches(request,network) }
        if (validated.size >= 16) validated.removeFirst()
        validated.addLast(Evidence(request,network,expires))
    }
}
