package app.grandvisor.tiled

import androidx.media3.common.Player

/** One-shot main-looper rendezvous. Either renderer can become ready during
 * the next producer read. Disarm before touching playback to avoid reentry. */
internal class RollingStartupWake(
    private val video: Player,
    private val audio: Player,
    private val admit: () -> Boolean,
    private val start: () -> Unit,
) : Player.Listener, AutoCloseable {
    private var armed = false
    private var checking = false

    fun attach() {
        check(!armed && video !== audio)
        armed = true
        video.addListener(this)
        audio.addListener(this)
        checkReady()
    }

    override fun onEvents(player: Player, events: Player.Events) = checkReady()

    fun checkReady() {
        if (!armed || checking || video.playbackState != Player.STATE_READY ||
            audio.playbackState != Player.STATE_READY) return
        checking = true
        try {
            // A buffered video-only alignment can synchronously send another
            // event, retire this wake or put the renderer back in BUFFERING.
            if (!admit() || !armed || video.playbackState != Player.STATE_READY ||
                audio.playbackState != Player.STATE_READY) return
            close()
            start()
        } finally { checking = false }
    }

    override fun close() {
        if (!armed) return
        armed = false
        video.removeListener(this)
        audio.removeListener(this)
    }
}

/** A rolling seek may decode from an earlier SAP only inside the actual
 * installed window. Ambiguous or clipped starts cannot qualify. */
internal fun rollingRecoveryEntry(entries: List<ArchivePhaseWindow>, offsetUs: Long, targetMs: Long): ArchivePhaseWindow? {
    if (offsetUs !in 0L..604_800_000_000L || targetMs !in 0L..604_800_000L) return null
    val targetUs = offsetUs + targetMs * 1_000L
    return entries.singleOrNull { targetUs >= it.startUs && targetUs < it.endUs }
        ?.takeIf { it.startUs >= offsetUs && it.phaseFor(targetUs, targetUs) != null }
}

/** One local video correction per installation. Never seek the programme,
 * chase an unbuffered timestamp or extend the installed window's budget. */
internal class RollingStartupAlignment {
    companion object {
        fun readyToCommit(ready: Boolean, videoDecoders: Int, positionMs: Long,
                          programmeMs: Long, bufferedUntilMs: Long): Boolean =
            ready && videoDecoders == 1 && positionMs >= 0 &&
                programmeMs in positionMs until bufferedUntilMs && programmeMs - positionMs <= 300L
    }

    private var corrected = false
    private var checkedRecovery = false

    /** A buffered video-only correction can briefly re-enter BUFFERING right
     * at the first deadline. Re-sample actual drift once. Never renew the
     * budget for an uncorrected startup, a second seek or an unknown clock. */
    fun correctionWaitMs(speed:Float, spareMs:Long, lagMs:Long?):Long {
        if (!corrected || checkedRecovery) return 0L
        checkedRecovery = true
        if (lagMs == null || lagMs !in 0L..299L || !speed.isFinite() || speed <= 0f) return 0L
        return minOf(spareMs.coerceAtLeast(0L), ((300L-lagMs)/maxOf(1.0,speed.toDouble())).toLong())
    }

    // spareMs is sampled from the programme *after* installation. Only
    // the independent video drift limit runs from the start of installation.
    fun waitMs(speed: Float, spareMs: Long, elapsedMs: Long = 0L): Long {
        if (speed <= 0f || !speed.isFinite() || spareMs <= 0 || elapsedMs < 0L) return 0L
        val limitMs = (300.0 / maxOf(1.0, speed.toDouble())).toLong()
        return minOf(spareMs, (limitMs - elapsedMs).coerceAtLeast(0L))
    }

    fun align(lagMs: Long, buffered: Boolean, retainedEdit: Boolean = false, seekVideo: () -> Unit) {
        if (corrected || !buffered || lagMs <= 60L || !retainedEdit && lagMs > 300L) return
        corrected = true
        seekVideo()
    }
}
