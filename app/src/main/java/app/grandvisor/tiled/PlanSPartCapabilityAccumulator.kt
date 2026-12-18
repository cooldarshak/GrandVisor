package app.grandvisor.tiled

/** Passive, bounded by caller; declared parts are NOT proven random-access media. */
internal class PlanSPartCapabilityAccumulator {
    private var parts = 0
    private var independent = 0
    private var preload = 0
    private var gaps = 0
    private var declaredCandidates = 0
    private var minCandidateUs = Long.MAX_VALUE
    private var maxCandidateUs = 0L
    private var encrypted = 0
    private var ranges = 0

    fun observe(independent: Boolean, preload: Boolean, gap: Boolean, durationUs: Long,
                hasMap: Boolean, hasRange: Boolean, encrypted: Boolean) {
        parts++
        if (independent) this.independent++
        if (preload) this.preload++
        if (gap) gaps++
        if (encrypted) this.encrypted++
        if (hasRange) ranges++
        if (independent && !preload && !gap && durationUs > 0 && hasMap) {
            declaredCandidates++
            minCandidateUs = minOf(minCandidateUs,durationUs)
            maxCandidateUs = maxOf(maxCandidateUs,durationUs)
        }
    }

    fun diagnosticFields(): String =
        "sampledParts=$parts independentDeclared=$independent preloadHints=$preload gapParts=$gaps " +
            "encryptedParts=$encrypted rangedParts=$ranges declaredCandidates=$declaredCandidates " +
            "minCandidateUs=${if (declaredCandidates > 0) minCandidateUs else -1} maxCandidateUs=${if (declaredCandidates > 0) maxCandidateUs else -1} " +
            "status=${if (parts == 0) "NO_PARTS_OBSERVED_IN_SAMPLE" else if (declaredCandidates == 0) "NO_DECLARED_INDEPENDENT_CANDIDATES" else "DECLARED_CANDIDATES_NOT_VERIFIED"}"
}
