package app.grandvisor

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator

/** The only production ExoPlayer construction boundary. Each caller supplies
 * its own allocator, and an explicit role. Existing buffering time floors and
 * DRM/renderer/track configuration are intentionally preserved. The measured
 * archive policy may stop optional loading, never evict samples or override
 * a rebuffer/startup decision. */
@OptIn(UnstableApi::class)
internal object PitwallPlayerMemoryPolicy {
    enum class Role { FEED, RECEIVER, RADIO, CLEAR_COMPOSED_FIXTURE }
    const val REBUFFER_FLOOR_MS = 2_000

    fun build(
        builder: ExoPlayer.Builder,
        allocator: DefaultAllocator,
        role: Role,
        archive: ArchiveForwardBufferPolicy? = null,
        archiveSoftBudgetMiB: Int = 55,
    ): ExoPlayer = builder.setLoadControl(loadControl(allocator, role, archive, archiveSoftBudgetMiB)).build()

    /** Shared by an explicitly staged direct source and its eventual player.
     * The source-only preload stage never selects tracks or loads samples. */
    fun loadControl(
        allocator: DefaultAllocator,
        role: Role,
        archive: ArchiveForwardBufferPolicy? = null,
        archiveSoftBudgetMiB: Int = 55,
    ): LoadControl {
        check((role == Role.FEED) == (archive != null))
        val control = DefaultLoadControl.Builder().setAllocator(allocator).apply {
            when (role) {
                Role.FEED -> setBufferDurationsMs(
                    DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, 1_000, REBUFFER_FLOOR_MS)
                Role.RECEIVER -> setBufferDurationsMs(5_000, 15_000, 1_000, REBUFFER_FLOOR_MS)
                Role.RADIO, Role.CLEAR_COMPOSED_FIXTURE -> Unit
            }
        }.build()
        val selected: LoadControl = if (archive != null)
            ArchiveMeasuredLoadControl(control, archive, archiveSoftBudgetMiB) { allocator.totalBytesAllocated.toLong() }
        else control
        return selected
    }
}
