package app.grandvisor.tiled

/** Scalar-only evidence from already inspected clear sample extents. Exact
 * normalized DTS/PTS and sample index must agree; no fractional rounding.
 * Even aligned IDRs do not prove range support, publication or safe decode. */
internal object PlanSRapEvidence {
    data class Candidate(val index: Int, val dts: Long, val pts: Long,
                         val byteStart: Int = -1, val byteEnd: Int = -1)
    data class Source(val scale: Long, val baseDts: Long, val syncCount: Int,
                      val inspected: Int, val idrs: List<Candidate>, val sourceBytes: Int = -1)
    private data class Ratio(val n: Long, val d: Long)
    private data class Key(val index: Int, val dts: Ratio, val pts: Ratio)
    private fun ratio(n: Long, d: Long): Ratio {
        require(d > 0 && n != Long.MIN_VALUE)
        var a = kotlin.math.abs(n)
        var b = d
        while (b != 0L) { val next = a % b; a = b; b = next }
        return Ratio(n / a, d / a)
    }
    private fun keys(source: Source): Set<Key> = source.idrs.map { candidate ->
        Key(candidate.index, ratio(Math.subtractExact(candidate.dts, source.baseDts), source.scale),
            ratio(Math.subtractExact(candidate.pts, source.baseDts), source.scale))
    }.toSet()
    /** A playable advertised unit must start at the same absolute media
     * clock, not merely at zero relative to each feed's own segment. */
    fun hasAlignedInitialIdr(sources: List<Source>): Boolean {
        if (sources.isEmpty() || sources.any { it.scale <= 0L }) return false
        val absolute = sources.map { source ->
            source.idrs.filter { it.index == 0 && it.dts == source.baseDts }
                .map { Key(it.index, ratio(it.dts, source.scale), ratio(it.pts, source.scale)) }.toSet()
        }
        return absolute.reduce { a, b -> a.intersect(b) }.isNotEmpty()
    }

    /** Absolute media-clock compatibility and exact response-byte evidence.
     * This is a potential arrival boundary, not an independently packaged
     * unit or permission to expose an incomplete source to Media3. */
    internal fun alignedPrefixEvidence(sources: List<Source>): List<Int> =
        alignedExtents(sources).map { it.second }

    private fun alignedExtents(sources: List<Source>): List<Pair<Int, Int>> {
        if (sources.isEmpty() || sources.any { it.sourceBytes <= 0 || it.scale <= 0 }) return emptyList()
        fun key(source: Source, candidate: Candidate) =
            Key(candidate.index, ratio(candidate.dts, source.scale), ratio(candidate.pts, source.scale))
        val bySource = sources.map { source ->
            source.idrs.filter { it.byteStart >= 0 && it.byteEnd > it.byteStart &&
                it.byteEnd <= source.sourceBytes }.associateBy { key(source,it) }
        }
        val shared = bySource.map { it.keys }.reduce { a,b -> a.intersect(b) }
        // For each aligned IDR, all source samples must have arrived. Report
        // the largest per-source percentage, conservatively rounded up.
        return shared.sortedBy { it.index }.map { aligned ->
            aligned.index to bySource.indices.maxOf { i ->
                val end = bySource[i].getValue(aligned).byteEnd.toLong()
                ((end * 100 + sources[i].sourceBytes - 1) / sources[i].sourceBytes).toInt()
            }
        }
    }

    fun describe(sources: List<Source>): String {
        require(sources.isNotEmpty())
        val aligned = sources.map(::keys).reduce { a, b -> a.intersect(b) }
        val extents = alignedExtents(sources)
        return "absoluteAlignedExtentCandidates=${extents.size} " +
            "absoluteAlignedIdrIndexes=${extents.joinToString(",") { it.first.toString() }.ifEmpty { "-" }} " +
            "earliestAllFeedPrefixPercent=${extents.firstOrNull()?.second ?: -1} " +
            "partialBoundaryScope=ARRIVAL_ESTIMATE_NOT_PUBLICATION " +
            "feeds=${sources.size} syncFlags=${sources.joinToString(",") { it.syncCount.toString() }} " +
            "inspected=${sources.joinToString(",") { it.inspected.toString() }} idrs=${sources.joinToString(",") { it.idrs.size.toString() }} " +
            "alignedIdrCandidates=${aligned.size} alignedInternalIdrCandidates=${aligned.count { it.index > 0 }} " +
            "sampleCapped=${sources.any { it.inspected < it.syncCount }} " +
            "scope=RELATIVE_DTS_PTS_IDR_CANDIDATE rangeAvailability=UNVERIFIED progressivePublication=NOT_TESTED"
    }
}
