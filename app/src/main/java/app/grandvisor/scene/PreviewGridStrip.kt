package app.grandvisor.scene

/** Test E reuses only the active clear decoder. A second advancing EGL submission
 * verifies the shared source clock. It cannot attest to motion inside every crop. */
internal class PreviewGridStrip(
    val owner: SceneCodecTimestampCorrelation,
    val atlas: InstalledAtlasDescriptor,
    val regions: List<VideoSourceRect>,
    private val startNs: Long,
) {
    val clock = PreviewGridClock(startNs)
    @Volatile var active = true
    init { require(regions.size in 2..4) }

    fun scene(w: Int, h: Int): VideoScene = VideoScene(
        width = w.toFloat(), height = h.toFloat(), atlasWidth = atlas.displayWidth,
        atlasHeight = atlas.displayHeight, sources = regions.size,
        windows = previewWindows(regions.indices.toList(), w, h),
        atlasColumns = 1, sourceRects = regions, atlasGeneration = atlas.generation,
        sourceRevision = atlas.sourceRevision, codecFormatId = atlas.codecFormatId
    )

    fun submitted(latchNs: Long) {
        if (!active || clock.elapsedMs != null) return
        val frame = owner.latestSubmittedFrame() ?: return
        if (frame.latchNs == latchNs && owner.activeEpochFor(atlas) == frame.generation)
            clock.accept(frame.generation, latchNs, frame.ptsUs, System.nanoTime())
    }
}

internal class PreviewGridClock(private val startNs: Long) {
    private var epoch = -1L
    private var lastLatch = -1L
    private var lastPts = -1L
    @Volatile var elapsedMs: Double? = null
        private set

    fun accept(generation: Long, latchNs: Long, ptsUs: Long, sentNs: Long) {
        if (elapsedMs != null || generation < 0 || ptsUs < 0 || latchNs < startNs ||
            sentNs < latchNs || latchNs <= lastLatch) return
        if (epoch == generation && ptsUs > lastPts && ptsUs-lastPts <= 1_250_000L &&
            latchNs-lastLatch <= 1_250_000_000L) elapsedMs = (sentNs-startNs)/1e6
        epoch = generation
        lastLatch = latchNs
        lastPts = ptsUs
    }
}
