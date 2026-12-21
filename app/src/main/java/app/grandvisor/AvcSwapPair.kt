package app.grandvisor

import app.grandvisor.scene.VideoScene

/** One decoder generation, one camera ordering. Only called after a
 * successful EGL swap. Publish the first pair without retaining a Surface. */
internal class AvcSwapPair(private val tileIds: List<Int>, private val previousNs: Long = 0L) {
    data class PairProof(val firstNs: Long, val confirmedNs: Long, val firstUs: Long, val confirmedUs: Long, val previousNs: Long = 0L)
    private var firstNs = 0L
    private var firstUs = -1L
    @Volatile var proof: PairProof? = null
        private set

    fun submitted(scene: VideoScene, mediaUs: Long, timeNs: Long) {
        if (proof != null) return
        if (mediaUs < 0 || scene.sources != tileIds.size || scene.windows.size != tileIds.size ||
            scene.windows.indices.any { i ->
                val w = scene.windows[i]
                w.source != i || w.id != tileIds[i] || !(w.width > 0 && w.height > 0 &&
                    w.x < scene.width && w.y < scene.height && w.x + w.width > 0 && w.y + w.height > 0)
            }) {
            firstUs = -1
            return
        }
        if (firstUs >= 0 && mediaUs > firstUs && timeNs > firstNs) {
            proof = PairProof(firstNs, timeNs, firstUs, mediaUs, previousNs)
        } else {
            firstUs = mediaUs
            firstNs = timeNs
        }
    }
}
