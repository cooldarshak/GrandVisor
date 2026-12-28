package app.grandvisor.tiled

/** A preflight permits trying a real native composition. It never authorizes a reveal.
 * The foreground still has to prove independent sample entry, clocks, output and motion. */
internal object OnboardPreview {
    fun candidates(ceiling: Int, advertised: Collection<Int>) =
        listOf(270, 360).filter { it < ceiling && it in advertised }

    fun preflight(active: List<HevcMixedArchiveAtlasPlan.Source>, offer: HevcMixedArchiveAtlasPlan.Source,
                  height: Int, rate: Double, programmeRate: Double, capacity: (Int, Int) -> Boolean,
                  current: () -> Boolean, gridTrial: Boolean = false): String {
        val sps = offer.sps
        val main = active.firstOrNull()?.sps ?: return "NO_PROGRAMME"
        if (height !in listOf(270,360,540) || sps.displayHeight != height ||
            sps.displayWidth * 9 != height * 16) return "DISPLAY"
        if (!rate.isFinite() || !programmeRate.isFinite() || rate <= 0 ||
            kotlin.math.abs(rate - programmeRate) > 0.001) return "RATE"
        if (main.profileTierLevel.profileIdc != sps.profileTierLevel.profileIdc ||
            main.bitDepthLuma != sps.bitDepthLuma || main.bitDepthChroma != sps.bitDepthChroma ||
            main.chromaFormatIdc != sps.chromaFormatIdc || main.ctbSize != sps.ctbSize ||
            main.separateColourPlane != sps.separateColourPlane) return "FORMAT"
        val a = main.vuiMetadata
        val b = sps.vuiMetadata
        if (a?.colourPrimaries != b?.colourPrimaries || a?.transferCharacteristics != b?.transferCharacteristics ||
            a?.matrixCoefficients != b?.matrixCoefficients || a?.videoFullRange != b?.videoFullRange) return "COLOUR"
        var rejected = false
        val plan = HevcMixedArchiveAtlasPlan.choose(active + offer, gridTrial = gridTrial, checkCancelled = {
            if (!current()) throw kotlinx.coroutines.CancellationException("Preview invalidated")
        }) { w,h -> capacity(w,h).also { if (!it) rejected = true } }
        return when {
            plan != null -> "PREFLIGHT"
            rejected -> "DECODER"
            else -> "GRID"
        }
    }

    fun source(report: CmafBoxInspector.Report): HevcMixedArchiveAtlasPlan.Source? {
        if (report.errors.isNotEmpty() || !report.initializationSegmentPresent ||
            report.tracks.any { it.encrypted }) return null
        val config = report.tracks.singleOrNull { it.handler == "vide" }?.hevcConfiguration ?: return null
        return HevcMixedArchiveAtlasPlan.Source(config.vps.singleOrNull() ?: return null,
            config.sps.singleOrNull() ?: return null, config.pps.singleOrNull() ?: return null)
    }
}
