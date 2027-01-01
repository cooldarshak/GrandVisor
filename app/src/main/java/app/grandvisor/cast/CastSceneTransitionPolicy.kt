package app.grandvisor.cast

import app.grandvisor.scene.VideoScene
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** The receiver accepts new authenticated source geometry without changing feed identity. */
internal object CastSceneTransitionPolicy {
    /**
     * A sender may move/resize/reorder windows, or publish a new encoded
     * atlas when a rolling HEVC rendition changes quality. The existing
     * decoder handles Media3 track format changes; no extra player is used.
     * Any unexpected substitution of a source identity fails closed.
     */
    fun valid(previous: VideoScene, next: VideoScene, direct: Boolean, container: String? = null): Boolean {
        next.quads() // Bounds, crop validity, unique window IDs, finite layout.
        require(previous.sources == next.sources) {
            "Changing the selected feed count requires a new authorized playback"
        }
        val priorMapping = previous.windows.associate { it.id to it.source }
        val nextMapping = next.windows.associate { it.id to it.source }
        require(priorMapping == nextMapping) {
            "Cast source identities changed without a new authorized playback"
        }
        val changed = !next.sameEncodedAtlasAs(previous)
        require(!direct || !changed) {
            "Direct playback picture geometry is owned by Media3, not scene messages"
        }
        // Archive HLS can still have frames queued under the old crop map.
        // A scene message carries no media boundary for changing that map.
        if (changed) require(!container.equals("application/x-mpegurl", ignoreCase = true) &&
            !container.equals("application/vnd.apple.mpegurl", ignoreCase = true)) {
            "Changing archive source crops requires a new load"
        }
        return changed
    }

    /** A new Director load must show every requested source. Only a later
     * layout edit may temporarily hide an installed camera for undo. */
    fun requireDirectorLoad(scene: VideoScene) {
        require(scene.windows.size == scene.sources &&
            scene.windows.map { it.source }.toSet() == (0 until scene.sources).toSet()) {
            "The camera selection must include every source in the new picture"
        }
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


/** Retirement callbacks can wake a request but only the live owner and
 * inventory can admit it. Compose signals cover selection and busy state. */
internal suspend fun awaitCastQualityAdmission(
    ownerChanges: Flow<Pair<Boolean, Boolean>>,
    retirementWake: Flow<Long>,
    sameOwner: () -> Boolean,
    transitionPending: () -> Boolean,
): Boolean = ownerChanges.combine(retirementWake) { _, _ ->
    when {
        !sameOwner() -> false
        !transitionPending() -> true
        else -> null
    }
}.first { it != null } == true
