package app.grandvisor

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.VideoSourceRect
import app.grandvisor.scene.VideoWindow
import org.junit.Assert.*
import org.junit.Test

class PlanSVisualEvidenceTest {
    private val expected = listOf(
        PlanSVisualEvidence.ExpectedWindow(1, "main", 0f, 0f, 960f, 540f),
        PlanSVisualEvidence.ExpectedWindow(2, "onboard", 480f, 270f, 960f, 540f))
    private val atlas = InstalledAtlasDescriptor(Any(), listOf("onboard", "main"), 1920, 1080,
        1920, 1088, 2, 960, 1088, 960, 1080,
        listOf(VideoSourceRect(0,0,960,1080), VideoSourceRect(960,0,960,1080)), 50.0, "current")
    private val windows = expected.map {
        VideoWindow(it.id, atlas.sourceLabels.indexOf(it.label), it.x, it.y, it.width, it.height, 0f)
    }

    @Test fun retainedCloseNeedsExactSurvivorAndSubmittedScene() {
        val before = PlanSVisualEvidence.Removal(atlas,expected.associate { it.id to it.label })
        val survivors = expected.take(1)
        val scene = atlas.scene(1920f,1080f,windows.take(1))
        assertFalse(before.matches(atlas,survivors,scene,null))
        assertFalse(before.matches(atlas,survivors,scene,atlas.scene(1920f,1080f,windows)))
        assertFalse(before.matches(atlas,listOf(expected.first().copy(id=2)),scene,scene))
        assertFalse(before.matches(atlas,expected,scene,scene))
        assertTrue(before.matches(atlas,survivors,scene,scene))
        fun check(projected:Boolean, generation:Long?=atlas.generation) =
            PlanSVisualEvidence.check(1920f,1080f,survivors,atlas,scene,generation,true,projected)
        assertEquals("ATLAS_IDENTITY_MISMATCH",check(false).reason)
        assertEquals(PlanSVisualEvidence.Verdict.PASS,check(true).verdict)
        assertEquals(PlanSVisualEvidence.Verdict.UNVERIFIED,check(true,null).verdict)
    }

    @Test fun correctReorderedAtlasAndIntentionalOverlapPassMetadataOnly() {
        val scene = atlas.scene(1920f,1080f,windows)
        assertEquals(PlanSVisualEvidence.Verdict.PASS,
            PlanSVisualEvidence.check(1920f,1080f,expected,atlas,scene,atlas.generation,true).verdict)
        assertEquals(PlanSVisualEvidence.Verdict.UNVERIFIED,
            PlanSVisualEvidence.check(1920f,1080f,expected,atlas,scene,null,true).verdict)
    }

    @Test fun staleAtlasAndWrongSourceCannotQualify() {
        val scene = atlas.scene(1920f,1080f,windows)
        assertEquals("ATLAS_IDENTITY_MISMATCH", PlanSVisualEvidence.check(
            1920f,1080f,expected,atlas,scene.copy(atlasGeneration=atlas.generation+1),atlas.generation,true).reason)
        assertEquals("WINDOW_SOURCE_OR_GEOMETRY_MISMATCH", PlanSVisualEvidence.check(
            1920f,1080f,expected,atlas,scene.copy(windows=windows.map{it.copy(source=1-it.source)}),
            atlas.generation,true).reason)
        assertEquals("INVALID_ATLAS_CROP", PlanSVisualEvidence.check(
            1920f,1080f,expected,atlas,scene.copy(sourceRects=listOf(VideoSourceRect(0,0,1,1),
                VideoSourceRect(1900,0,100,100))),atlas.generation,true).reason)
    }

    @Test fun directBoundsAndDuplicateLabelsAreChecked() {
        assertEquals("DIRECT_WINDOW_GEOMETRY_ONLY",
            PlanSVisualEvidence.check(1920f,1080f,expected.take(1),null,null,null,false).reason)
        assertEquals("DUPLICATE_OR_MISSING_FEED",
            PlanSVisualEvidence.check(1920f,1080f,expected.map{it.copy(label="main")},atlas,null,null,true).reason)
        assertEquals("DESTINATION_OUTSIDE_CANVAS",
            PlanSVisualEvidence.check(800f,1080f,expected.take(1),null,null,null,false).reason)
    }

    @Test fun projectedSubsetNeedsExplicitAdmissionAndExactCrop() {
        val scene = atlas.scene(1920f, 1080f, windows.take(1))
        val subset = expected.take(1)
        assertEquals("ATLAS_IDENTITY_MISMATCH", PlanSVisualEvidence.check(
            1920f, 1080f, subset, atlas, scene, atlas.generation, true
        ).reason)
        assertEquals("PROJECTED_ATLAS_SUBSET_MAPPING_AND_SUBMISSION_ONLY", PlanSVisualEvidence.check(
            1920f, 1080f, subset, atlas, scene, atlas.generation, true, projectedClearSubset = true
        ).reason)
        assertEquals("WINDOW_SOURCE_OR_GEOMETRY_MISMATCH", PlanSVisualEvidence.check(
            1920f, 1080f, subset, atlas, scene.copy(windows = windows.takeLast(1)), atlas.generation, true,
            projectedClearSubset = true
        ).reason)
    }
}
