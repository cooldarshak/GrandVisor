package app.grandvisor

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow

/** Metadata and window geometry checks only; they cannot certify displayed pixels.
 * Intentional overlap is allowed. Nothing in this check reads protected images. */
internal object PlanSVisualEvidence {
    enum class Verdict { PASS, FAIL, UNVERIFIED }
    data class Result(val verdict: Verdict, val reason: String)
    data class ExpectedWindow(val id: Int, val label: String, val x: Float, val y: Float,
                              val width: Float, val height: Float)

    // During an adaptive close the layout changes before the decoder can replace its graph.
    // Prove a single removal from this exact atlas, including the renderer's submitted model.
    class Removal(val atlas: InstalledAtlasDescriptor, val before: Map<Int,String>) {
        fun matches(current: InstalledAtlasDescriptor, expected: List<ExpectedWindow>,
                    scene: VideoScene?, submitted: VideoScene?): Boolean =
            atlas === current && scene != null && submitted == scene &&
                before.size == expected.size + 1 && before.values.toSet().size == before.size &&
                atlas.sourceLabels.containsAll(before.values) &&
                expected.all { before[it.id] == it.label }
    }

    fun check(width: Float, height: Float, expected: List<ExpectedWindow>,
              atlas: InstalledAtlasDescriptor?, scene: VideoScene?, submittedGeneration: Long?,
              composed: Boolean, projectedClearSubset: Boolean = false): Result {
        if (!width.isFinite() || !height.isFinite() || width <= 0 || height <= 0)
            return Result(Verdict.UNVERIFIED, "CANVAS_UNAVAILABLE")
        if (expected.isEmpty() || expected.map { it.id }.distinct().size != expected.size ||
            expected.map { it.label }.distinct().size != expected.size)
            return Result(Verdict.FAIL, "DUPLICATE_OR_MISSING_FEED")
        if (expected.any { window ->
            !window.x.isFinite() || !window.y.isFinite() || !window.width.isFinite() || !window.height.isFinite() ||
                window.width <= 0 || window.height <= 0 || window.x < -1f || window.y < -1f ||
                window.x + window.width > width + 1f || window.y + window.height > height + 1f
        }) return Result(Verdict.FAIL, "DESTINATION_OUTSIDE_CANVAS")
        if (!composed) return if (expected.size == 1 && atlas == null)
            Result(Verdict.PASS, "DIRECT_WINDOW_GEOMETRY_ONLY")
            else Result(Verdict.FAIL, "DIRECT_OWNER_MISMATCH")
        if (atlas == null || scene == null) return Result(Verdict.UNVERIFIED, "ATLAS_UNAVAILABLE")
        val sourceSet = atlas.sourceLabels.toSet()
        val requested = expected.map { it.label }.toSet()
        val validSources = if (projectedClearSubset) sourceSet.containsAll(requested)
            else atlas.sourceLabels.size == expected.size && sourceSet == requested
        if (!validSources || scene.atlasGeneration != atlas.generation || scene.codecFormatId != atlas.codecFormatId)
            return Result(Verdict.FAIL, "ATLAS_IDENTITY_MISMATCH")
        val byId = expected.associateBy { it.id }
        if (scene.windows.size != expected.size || scene.windows.map { it.id }.distinct().size != expected.size ||
            scene.windows.any { window -> !matches(window, byId[window.id], atlas) })
            return Result(Verdict.FAIL, "WINDOW_SOURCE_OR_GEOMETRY_MISMATCH")
        if (runCatching { scene.quads() }.isFailure)
            return Result(Verdict.FAIL, "INVALID_ATLAS_CROP")
        if (submittedGeneration != atlas.generation)
            return Result(Verdict.UNVERIFIED, "NO_CURRENT_ATLAS_EGL_SUBMISSION")
        return Result(Verdict.PASS, if (projectedClearSubset) "PROJECTED_ATLAS_SUBSET_MAPPING_AND_SUBMISSION_ONLY" else "ATLAS_MAPPING_AND_SUBMISSION_ONLY")
    }

    private fun matches(window: VideoWindow, expected: ExpectedWindow?, atlas: InstalledAtlasDescriptor): Boolean =
        expected != null && atlas.sourceLabels.getOrNull(window.source) == expected.label &&
            window.x == expected.x && window.y == expected.y &&
            window.width == expected.width && window.height == expected.height
}
