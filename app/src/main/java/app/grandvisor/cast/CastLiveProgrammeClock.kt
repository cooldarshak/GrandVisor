package app.grandvisor.cast

import app.grandvisor.ManifestProtocol
import app.grandvisor.tiled.CmafWindowTiming

/** The fixed programme clock already used to publish a native live relay. */
internal data class CastLiveProgrammeClock(
    val utcBaseMs: Long,
    val dashOffsetMs: Long,
    val hlsOffsetMs: Long,
) {
    init { require(utcBaseMs > 0L) }

    fun dashPosition(positionMs: Long) = Math.subtractExact(positionMs, dashOffsetMs).coerceAtLeast(0L)

    internal val dashPublicationOriginMs get() = Math.addExact(utcBaseMs, dashOffsetMs)

    internal fun dashSourceTimeUs(programmeUs: Long): Long =
        Math.subtractExact(programmeUs, Math.multiplyExact(dashOffsetMs, 1_000L))

    fun hlsPosition(positionMs: Long) = Math.subtractExact(positionMs, hlsOffsetMs).coerceAtLeast(0L)

    fun windowOnProgrammeClock(sourceWindow: CmafWindowTiming, protocol: ManifestProtocol): CmafWindowTiming? {
        val offset = when (protocol) {
            ManifestProtocol.DASH -> dashOffsetMs
            ManifestProtocol.HLS -> hlsOffsetMs
            ManifestProtocol.UNKNOWN -> return null
        }
        return sourceWindow.shifted(Math.multiplyExact(offset, 1_000L))
    }

    fun fromLocalWindow(windowUtcMs: Long?, positionMs: Long): Long? {
        if (windowUtcMs == null || windowUtcMs <= 0L || positionMs < 0L) return null
        return Math.subtractExact(Math.addExact(windowUtcMs, positionMs), utcBaseMs).takeIf { it >= 0L }
    }
}
