package app.grandvisor.tiled

/** One bounded clear-only descriptor per producer. The exact initialization
 * bytes, report identities, ordered cells and epoch all have to match. Media
 * bytes/validation, source authorization and native admission are not cached. */
internal class NativeClearGeometryCache {
    private class Entry(
        val epoch: Long, val grid: HevcOutputGridDimensions,
        val cells: List<HevcTizenGridComposer.CellSelection>,
        val track: Long, val rateNumerator: Int, val rateDenominator: Int,
        val inits: List<ByteArray>, val reports: List<CmafBoxInspector.Report?>,
        val prior: ByteArray?, val layout: NativeClearArchiveJob.PreparedLayout,
    ) {
        fun matches(epoch: Long, request: HevcClearCmafGridComposer.Request, prior: ByteArray?): Boolean =
            this.epoch == epoch && grid == request.outputGrid && cells == request.cells &&
                track == request.outputTrackId && rateNumerator == request.frameRateNumerator &&
                rateDenominator == request.frameRateDenominator &&
                layout.geometry.fullCodedCanvas == request.fullCodedCanvas &&
                (if (this.prior == null) prior == null else prior != null && this.prior.contentEquals(prior)) &&
                inits.size == request.feeds.size && inits.indices.all { i ->
                    reports[i] === request.feeds[i].validatedInitialization &&
                        inits[i].contentEquals(request.feeds[i].initializationSegment)
                }

        fun wipe() { inits.forEach { it.fill(0) }; prior?.fill(0) }
    }

    private var entry: Entry? = null
    var hits = 0L
        private set
    var builds = 0L
        private set

    fun prepare(epoch: Long, request: HevcClearCmafGridComposer.Request, prior: ByteArray?,
                geometry: () -> NativeClearArchiveJob.Geometry): NativeClearArchiveJob.PreparedLayout {
        entry?.let {
            if (it.matches(epoch, request, prior)) {
                hits++
                return it.layout
            }
        }
        clear()
        val layout = NativeClearArchiveJob.PreparedLayout.create(geometry(), request.feeds.size)
        builds++
        val size = request.feeds.sumOf { it.initializationSegment.size.toLong() } + (prior?.size ?: 0)
        // Avoid retaining an additional unbounded copy of large codec metadata.
        if (size <= MAX_CACHED_INITIALIZATION_BYTES && request.feeds.all { it.validatedInitialization != null }) {
            entry = Entry(epoch, request.outputGrid, request.cells.toList(), request.outputTrackId,
                request.frameRateNumerator, request.frameRateDenominator,
                request.feeds.map { it.initializationSegment.copyOf() },
                request.feeds.map { it.validatedInitialization }, prior?.copyOf(), layout)
        }
        return layout
    }

    fun clear() {
        entry?.wipe()
        entry = null
    }

    companion object {
        private const val MAX_CACHED_INITIALIZATION_BYTES = 1024 * 1024L
    }
}
