package app.grandvisor

import androidx.media3.common.Format
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.DrmSessionManager

/** Clear HLS audio needs no placeholder DRM session. A pre-acquired
 * reference can otherwise post to a dead playback looper when the HLS
 * loader releases its sample queue asynchronously after player.release(). */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ArchiveProgrammeDrm(private val manager: DrmSessionManager) : DrmSessionManager by manager {
    override fun prepare() = manager.prepare()
    override fun release() = manager.release()
    override fun preacquireSession(
        eventDispatcher: DrmSessionEventListener.EventDispatcher?, format: Format,
    ): DrmSessionManager.DrmSessionReference =
        if (format.drmInitData == null) DrmSessionManager.DrmSessionReference.EMPTY
        else manager.preacquireSession(eventDispatcher, format)
}
