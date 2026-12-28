package app.grandvisor.cast

import app.grandvisor.scene.VideoScene

/** The receiver accepts new authenticated source geometry without changing feed identity. */
internal object CastSceneTransitionPolicy {
    /**
     * A sender may move/resize/reorder windows, or publish a new encoded
     * atlas when a rolling HEVC rendition changes quality. The existing
     * decoder handles Media3 track format changes; no extra player is used.
     * Any unexpected substitution of a source identity fails closed.
     */
    fun valid(previous: VideoScene, next: VideoScene, direct: Boolean): Boolean {
        next.quads() // Bounds, crop validity, unique window IDs, finite layout.
        require(previous.sources == next.sources) {
            "Changing the selected feed count requires a new authorized playback"
        }
        val priorMapping = previous.windows.associate { it.id to it.source }
        val nextMapping = next.windows.associate { it.id to it.source }
        require(priorMapping == nextMapping) {
            "Cast source identities changed without a new authorized playback"
        }
        require(!direct || next.sameEncodedAtlasAs(previous)) {
            "Direct playback picture geometry is owned by Media3, not scene messages"
        }
        return !next.sameEncodedAtlasAs(previous)
    }

    /** Install every authorized identity while drawing the original windows only.
     * A retained update can reveal a hidden source but cannot change its binding. */
    fun requireMask(all: VideoScene, visible: VideoScene, programme: Int) {
        all.quads()
        require(all.windows.size == all.sources && visible.windows.size < all.sources)
        require(all.windows.map { it.source }.toSet() == (0 until all.sources).toSet())
        require(visible.windows.distinctBy { it.source }.size == visible.windows.size)
        requireRetained(all,visible,all,programme)
    }

    /** A native relay may veil installed cameras while a replacement prepares. */
    fun requireRetained(previous: VideoScene, next: VideoScene, installed: VideoScene, programmeSource: Int) {
        next.quads()
        require(installed.sources in 2..NativeCastFeedLimit.CURRENT && previous.sources == installed.sources &&
            next.sources == installed.sources && next.windows.size in 1..installed.sources)
        require(next.sameEncodedAtlasAs(previous)) { "A retained layout must use the running atlas geometry" }
        require(next.windows.any { it.source == programmeSource }) { "The installed programme must stay visible" }
        val authorized = installed.windows.associate { it.id to it.source }
        require(next.windows.all { authorized[it.id] == it.source }) { "Camera is outside the installed playback" }
    }
}

/** Baked capture is tied to the installed archive, not merely the requested
 * height. Wait for a different validated source and its one active decoder. */
internal object BakedQualityTransitionPolicy {
    fun canRestart(
        previousArchive: Any,
        installedArchive: Any?,
        preparing: Boolean,
        firstFrame: Boolean,
        activeDecoders: Int,
        playing: Boolean,
    ): Boolean = !preparing && installedArchive != null && installedArchive !== previousArchive &&
        firstFrame && activeDecoders == 1 && playing
}
