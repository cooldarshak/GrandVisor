package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class SceneAtlasFrameFenceTest {
    private class CropFixture(val local: Boolean = false) {
        val fence = SceneAtlasFrameFence()
        val surface = Any()
        val current = InstalledAtlasDescriptor(Any(), listOf("main", "1012"), 1920, 1080, 1920, 1088,
            2, 960, 1088, 960, 1080, listOf(VideoSourceRect(0,0,960,1080), VideoSourceRect(960,0,640,360)),
            50.0, "same")
        val windows = listOf(VideoWindow(1,0,0f,0f,960f,540f,1f), VideoWindow(2,1,480f,0f,480f,270f,2f))
        val original = current.scene(960f,540f,windows)
        fun target(owner: Any = current.owner, format: String = "same", codedHeight: Int = 1088) =
            InstalledAtlasDescriptor(owner, current.sourceLabels, 1920,1080,1920,codedHeight,
                2,960,1088,960,1080,listOf(current.sourceRects.first(), VideoSourceRect(960,0,960,540)),
                50.0,format,current.generation)
        val next = target()
        val updated = next.scene(960f,540f,windows)
        init {
            fence.install(current, original.takeUnless { local })
            fence.attach(surface,current.generation)
            fence.acknowledgeOutput(surface)
        }
        fun frame(pts: Long, release: Long, id: String = "same") =
            fence.codecFrame(id,1920,1080,pts,release,release - 1L)
    }

    @Test fun cropFollowsCallbackMediaTimeAcrossRedrawsAndSameTimelineSeeks() = with(CropFixture()) {
        assertTrue(fence.stageAtPresentationTime(current,next,updated,100L))
        frame(100,8000)
        frame(99,6000)
        assertTrue(fence.allows(surface,current.generation,6000,8100))
        assertEquals(original,fence.sceneForSample(original))
        assertTrue(fence.recordSubmission(surface,current.generation,8100))
        assertSame(current,fence.submittedDescriptor())
        assertTrue(fence.allows(surface,current.generation,8000,8200))
        assertFalse(fence.recordSubmission(surface,current.generation,8200))
        assertEquals(updated,fence.sceneForSample(original))
        assertTrue(fence.recordSubmission(surface,current.generation,8200))
        assertSame(next,fence.submittedDescriptor())
        assertEquals(100L,fence.installedSubmissionUs(next))
        assertNull(fence.installedSubmissionUs(current))
        val moved = original.copy(windows = windows.map { it.copy(x = it.x + 4f) }, submissionRevision = 7)
        assertTrue(fence.allows(surface,current.generation,8000,8200))
        assertEquals(updated.copy(windows = moved.windows, submissionRevision = 7),fence.sceneForSample(moved))
        assertFalse(fence.cancelAtPresentationTime(next))
        fence.clearFrames()
        assertNull(fence.submittedDescriptor())
        assertFalse(fence.allows(surface,current.generation,8000,8300))
        frame(80,9000)
        assertTrue(fence.allows(surface,current.generation,9000,9100))
        assertEquals(original,fence.sceneForSample(original))
        assertTrue(fence.recordSubmission(surface,current.generation,9100))
        assertSame(current,fence.submittedDescriptor())
        assertNull(fence.installedSubmissionUs(next))
    }

    @Test fun reservedProgrammeRevealsCameraOnlyAtThePublishedPicture() {
        val fence = SceneAtlasFrameFence()
        val owner = Any()
        val surface = Any()
        val current = InstalledAtlasDescriptor(owner, listOf("main"), 1920, 1080, 1920, 1088,
            2, 960, 1088, 960, 1080, emptyList(), 50.0, "same", encodedSlots = 2)
        fun target(labels: List<String>) = InstalledAtlasDescriptor(owner, labels, 1920, 1080, 1920, 1088,
            2, 960, 1088, 960, 1080, emptyList(), 50.0, "same", current.generation)
        val next = target(listOf("main", "driver"))
        val programme = VideoWindow(1, 0, 0f, 0f, 960f, 540f, 1f)
        val onboard = VideoWindow(2, 1, 480f, 0f, 480f, 270f, 2f)
        val old = current.scene(960f, 540f, listOf(programme))
        val updated = next.scene(960f, 540f, listOf(programme, onboard))
        fence.install(current, old)
        assertTrue(fence.attach(surface, current.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        val wrongAnchor = target(listOf("other", "driver"))
        assertFalse(fence.stageAtPresentationTime(current, wrongAnchor,
            wrongAnchor.scene(960f, 540f, updated.windows), 100L))
        assertTrue(fence.stageAtPresentationTime(current, next, updated, 100L))
        assertTrue(fence.ownsUnservedBoundary(next, 100L))
        assertFalse(fence.ownsUnservedBoundary(next, 101L))
        assertFalse(fence.ownsUnservedBoundary(wrongAnchor, 100L))

        fence.codecFrame("same", 1920, 1080, 99L, 6000L, 5999L)
        assertTrue(fence.allows(surface, current.generation, 6000L, 6100L))
        assertEquals(old, fence.sceneForSample(updated))
        assertTrue(fence.recordSubmission(surface, current.generation, 6100L))
        assertSame(current, fence.submittedDescriptor())

        fence.codecFrame("same", 1920, 1080, 100L, 8000L, 7999L)
        assertFalse(fence.ownsUnservedBoundary(next, 100L))
        assertTrue(fence.allows(surface, current.generation, 8000L, 8100L))
        assertEquals(updated, fence.sceneForSample(old))
        assertTrue(fence.recordSubmission(surface, current.generation, 8100L))
        assertSame(next, fence.submittedDescriptor())
        assertTrue(fence.drewTimedCrop(old, updated))
        assertFalse(fence.promoteReservedCamera(wrongAnchor))
        assertTrue(fence.promoteReservedCamera(next))
        assertSame(next, fence.installedDescriptor())
        assertTrue(fence.attachedTo(surface, next))
        assertEquals(100L, fence.installedSubmissionUs(next))
        val region = VideoScene.OutputBounds(20, 30, 940, 510)
        assertEquals(updated, updated.translatedTo(region).onCanvas(old, region))
        assertSame(updated, updated.onCanvas(old, null))
    }

    @Test fun reservedCameraCannotBePromotedBeforeItsPictureIsActuallySubmitted() {
        val fence = SceneAtlasFrameFence()
        val owner = Any()
        val surface = Any()
        val otherSurface = Any()
        val current = InstalledAtlasDescriptor(owner, listOf("main"), 1920, 1080, 1920, 1088,
            2, 960, 1088, 960, 1080, emptyList(), 50.0, "same", encodedSlots = 2)
        val next = InstalledAtlasDescriptor(owner, listOf("main", "driver"), 1920, 1080, 1920, 1088,
            2, 960, 1088, 960, 1080, emptyList(), 50.0, "same", current.generation)
        val programme = VideoWindow(1, 0, 0f, 0f, 960f, 540f, 1f)
        val camera = VideoWindow(2, 1, 480f, 0f, 480f, 270f, 2f)
        val old = current.scene(960f, 540f, listOf(programme))
        val target = next.scene(960f, 540f, listOf(programme, camera))
        fence.install(current, old)
        assertTrue(fence.attach(surface, current.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        assertTrue(fence.stageAtPresentationTime(current, next, target, 100L))
        assertFalse(fence.promoteReservedCamera(next))

        fence.codecFrame("same", 1920, 1080, 100L, 8000L, 7999L)
        assertTrue(fence.allows(surface, current.generation, 8000L, 8100L))
        assertEquals(target, fence.sceneForSample(old))
        assertFalse(fence.promoteReservedCamera(next))
        assertFalse(fence.recordSubmission(otherSurface, current.generation, 8100L))
        assertFalse(fence.promoteReservedCamera(next))

        assertTrue(fence.recordSubmission(surface, current.generation, 8100L))
        fence.clearFrames()
        assertFalse(fence.promoteReservedCamera(next))
        assertSame(current, fence.installedDescriptor())
        fence.codecFrame("same", 1920, 1080, 101L, 9000L, 8999L)
        assertTrue(fence.allows(surface, current.generation, 9000L, 9100L))
        assertEquals(target, fence.sceneForSample(old))
        assertTrue(fence.recordSubmission(surface, current.generation, 9100L))
        assertTrue(fence.promoteReservedCamera(next))
        assertTrue(fence.attachedTo(surface, next))
    }

    @Test fun suppressionKeepsThePublishedOwnerAndNeverCreditsTheRejectedCamera() {
        for (alreadyDrawn in listOf(false, true)) {
            val fence = SceneAtlasFrameFence()
            val owner = Any()
            val surface = Any()
            val old = InstalledAtlasDescriptor(owner, listOf("main"), 1920,1080,1920,1088,
                2,960,1088,960,1080,emptyList(),50.0,"same",encodedSlots = 2)
            val target = InstalledAtlasDescriptor(owner, listOf("main", "driver"), 1920,1080,1920,1088,
                2,960,1088,960,1080,emptyList(),50.0,"same",old.generation)
            val main = VideoWindow(1,0,0f,0f,960f,540f,0f)
            val camera = VideoWindow(2,1,480f,0f,480f,270f,1f)
            val original = old.scene(960f,540f,listOf(main))
            val cameraScene = target.scene(960f,540f,listOf(main,camera))
            fence.install(old, original)
            assertTrue(fence.attach(surface, old.generation))
            assertTrue(fence.acknowledgeOutput(surface))
            assertTrue(fence.stageAtPresentationTime(old,target,cameraScene,100L))
            if (alreadyDrawn) {
                fence.codecFrame("same",1920,1080,100L,8000L,7999L)
                assertTrue(fence.allows(surface,old.generation,8000L,8100L))
                assertEquals(cameraScene,fence.sceneForSample(original))
                assertTrue(fence.recordSubmission(surface,old.generation,8100L))
                assertSame(target,fence.submittedDescriptor())
            }
            assertTrue(fence.suppressPublishedReservedCamera(target))
            assertFalse(fence.promoteReservedCamera(target))
            assertFalse(fence.promoteSuppressedReservedCamera(target))
            fence.codecFrame("same",1920,1080,101L,9000L,8999L)
            assertTrue(fence.allows(surface,old.generation,9000L,9100L))
            val suppressed = fence.sceneForSample(original)
            assertEquals(listOf(main),suppressed.windows)
            assertEquals(target.sourceRevision,suppressed.sourceRevision)
            assertTrue(fence.recordSubmission(surface,old.generation,9100L))
            assertTrue(fence.promoteSuppressedReservedCamera(target))
            assertSame(target,fence.installedDescriptor())
            assertTrue(fence.attachedTo(surface,target))
        }
    }

    @Test fun aSeekDuringUnpublishedPreparationDoesNotLeaveTheBoundaryArmed() = with(CropFixture()) {
        assertTrue(fence.stageAtPresentationTime(current, next, updated, 100L))
        fence.clearFrames()
        assertFalse(fence.ownsUnservedBoundary(next, 100L))
        assertFalse(fence.discardUnpublishedBoundary(target()))
        assertTrue(fence.discardUnpublishedBoundary(next))
        assertTrue(fence.canReinstallInput(current))
    }

    @Test fun boundCropRequiresAuthorizedRevisionAndUniqueOnTimeMetadata() {
        for (local in listOf(true,false)) with(CropFixture(local)) {
            if (local) assertFalse(fence.stageAtPresentationTime(current,next,updated,100L))
            assertTrue(fence.stageAtPresentationTime(current,next,updated,100L,original))
            fun sample(release: Long, model: VideoScene = original) =
                fence.boundSceneForSample(surface,model,release,release + 10L,!local)
            assertNull(sample(4000))
            frame(99,5000)
            frame(100,5000)
            assertNull(sample(5000))
            frame(101,6000,"other")
            assertNull(sample(6000))
            frame(102,7000)
            assertNull(sample(7000,updated))
            assertEquals(updated,sample(7000))
            assertTrue(fence.recordSubmission(surface,current.generation,7010,current.sourceRevision))
            assertSame(next,fence.submittedDescriptor())
            fence.detach(surface)
            assertNull(fence.submittedDescriptor())
            assertNull(sample(7000))
        }
    }

    @Test fun lateOrCompetingCropReservationsCannotReplaceTheInstalledOwner() = with(CropFixture()) {
        for (bad in listOf(target(Any()),target(format = "other"),target(codedHeight = 1152))) {
            assertFalse(fence.stageAtPresentationTime(current,bad,bad.scene(960f,540f,windows),100L))
        }
        assertFalse(fence.stageAtPresentationTime(current,next,updated.copy(sourceRects = original.sourceRects),100L))
        assertTrue(fence.stageAtPresentationTime(current,next,updated,100L))
        assertFalse(fence.stageAtPresentationTime(current,next,updated,200L))
        assertFalse(fence.cancelAtPresentationTime(target()))
        assertTrue(fence.cancelAtPresentationTime(next))
        frame(100,5000)
        assertFalse(fence.stageAtPresentationTime(current,next,updated,100L))
        assertTrue(fence.canReinstallInput(current))
    }

    @Test fun firstStagedFrameCannotResurrectMaskedIncumbents() {
        val fence = SceneAtlasFrameFence()
        val previous = descriptor("old")
        val target = InstalledAtlasDescriptor(previous.owner, listOf("main","aux"), 1920,1080,1920,1088,
            2,960,1088,960,1080,emptyList(),50.0,"new",previous.generation)
        val surface = Any()
        fence.install(previous)
        assertTrue(fence.attach(surface, previous.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        val windows = listOf(VideoWindow(8,0,0f,0f,960f,540f,1f),VideoWindow(5,1,480f,0f,480f,540f,1f))
        val scene = target.scene(960f,540f,windows)
        assertFalse(fence.stageAdaptive(previous,target,scene,20L,setOf(88)))
        assertFalse(fence.stageAdaptive(previous,target,scene,20L,setOf(5,8)))
        assertFalse(fence.stageAdaptive(previous,target,scene.copy(windows=windows.take(1)),20L,setOf(5)))
        assertTrue(fence.stageAdaptive(previous,target,scene,20L,setOf(5)))
        fence.codecFrame(target.codecFormatId,1920,1080,30L,300_000L,290_000L)
        assertTrue(fence.allows(surface,previous.generation,300_000L,310_000L))
        val first = fence.sceneForSample(previous.scene(960f,540f,windows))
        assertEquals(windows.take(1),first.windows)
        assertEquals(2,scene.windows.size)
    }

    @Test fun pendingMaskRequiresExactSourceAndNeverAdmitsAnOldLatchOrReopensAWindow() {
        val fence = SceneAtlasFrameFence()
        val previous = descriptor("old")
        val target = InstalledAtlasDescriptor(previous.owner,listOf("main","A","B","C"),1920,1080,1920,1088,
            2,960,1088,960,1080,emptyList(),50.0,"new",previous.generation)
        val windows = listOf(4,9,12,18).mapIndexed { slot,id -> VideoWindow(id,slot,0f,0f,480f,270f,1f) }
        val old = previous.scene(960f,540f,windows.take(2))
        val full = target.scene(960f,540f,windows)
        val surface = Any()
        val source = Any()
        val splice = app.grandvisor.tiled.ArchiveVideoSplice<Any> { 1L }
        val spec = app.grandvisor.tiled.ArchiveVideoSplice.Spec(source,1,20L,100L,setOf(0),true)
        fun reduce(hidden: Set<Int>, now: Long, candidate: Any = source) =
            fence.reduceAdaptive(previous,candidate,"new",hidden,{ now }) { splice.pendingAdaptive(candidate) }
        val invalid = SceneAtlasFrameFence.Reduction.INVALID_MASK
        fence.install(previous)
        assertTrue(fence.attach(surface,previous.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        assertFalse(fence.stageAdaptive(previous,target,full.copy(sourceRevision=old.sourceRevision),20L))
        assertTrue(fence.stageAdaptive(previous,target,full,20L,source=source))
        fence.observeSplice({ splice.invalidateSubmission(source) },splice::submitted)
        assertEquals(SceneAtlasFrameFence.Reduction.STALE_SOURCE,reduce(setOf(9),1))
        assertTrue(splice.arm(spec))
        assertEquals(SceneAtlasFrameFence.Reduction.STALE_SOURCE,reduce(setOf(9),2,Any()))
        assertEquals(SceneAtlasFrameFence.Reduction.REDUCED,reduce(setOf(9),3))
        assertEquals(invalid,reduce(setOf(12),4))
        assertEquals(invalid,reduce(setOf(9,99),4))
        assertEquals(invalid,reduce(windows.map { it.id }.toSet(),4))
        assertSame(source,splice.claimBoundary(1))
        splice.opened(source,1,100L)
        fence.codecFrame("new",1920,1080,30L,300_000L,290_000L)
        assertTrue(fence.allows(surface,previous.generation,300_000L,310_000L))
        val prior = fence.sceneForSample(old)
        assertEquals(listOf(4,12,18),prior.windows.map { it.id })
        // Interleave GL sampling and a second removal on the host.
        assertEquals(SceneAtlasFrameFence.Reduction.REDUCED,reduce(setOf(9,12),320_000L))
        assertFalse(fence.recordSubmission(surface,previous.generation,310_000L))
        assertFalse(fence.allows(surface,previous.generation,300_000L,315_000L))
        assertNull(splice.firstSubmission(source))
        fence.codecFrame("new",1920,1080,40L,400_000L,390_000L)
        assertTrue(fence.allows(surface,previous.generation,400_000L,410_000L))
        val reduced = fence.sceneForSample(old)
        assertEquals(listOf(4,18),reduced.windows.map { it.id })
        assertEquals(listOf(0,3),reduced.windows.map { it.source })
        assertEquals(target.sourceRevision,reduced.sourceRevision)
        assertEquals(SceneAtlasFrameFence.Reduction.UNCHANGED,reduce(setOf(9,12),420_000L))
        assertTrue(fence.recordSubmission(surface,previous.generation,410_000L))
        assertFalse(fence.stagedSubmission(surface,prior,410_000L,40L))
        assertTrue(fence.stagedSubmission(surface,reduced,410_000L,40L))
        assertEquals(40L,splice.firstSubmission(source))
        assertNull(fence.installedSubmissionUs(target))
        // An already accepted splice stays publishable without granting
        // that earlier swap to a third, different visibility mask.
        assertEquals(SceneAtlasFrameFence.Reduction.REDUCED,reduce(setOf(9,12,18),430_000L))
        assertFalse(fence.recordSubmission(surface,previous.generation,410_000L))
        assertNull(fence.submittedGeneration())
        assertSame(target,fence.publishAdaptive("new",requireNotNull(splice.firstSubmission(source))))
        assertNotNull(splice.publish(source))
        assertFalse(splice.pendingAdaptive(source))
        assertEquals(SceneAtlasFrameFence.Reduction.NO_STAGE,reduce(setOf(9),440_000L))
        assertFalse(fence.allows(surface,previous.generation,400_000L,410_000L))
        fence.codecFrame("new",1920,1080,50L,500_000L,490_000L)
        assertTrue(fence.allows(surface,previous.generation,500_000L,510_000L))
        assertEquals(listOf(4),fence.sceneForSample(old).windows.map { it.id })
        assertTrue(fence.recordSubmission(surface,previous.generation,510_000L))
        assertNull(fence.installedSubmissionUs(previous))
        assertEquals(50L, fence.installedSubmissionUs(target))
        assertEquals(target.generation,fence.submittedGeneration())
        assertEquals(4,full.windows.size)
    }

    private fun descriptor(id: String, labels: List<String> = listOf("main", "onboard")) =
        InstalledAtlasDescriptor(Any(), labels, 1920, 1080, 1920, 1088, 2,
            960, 1088, 960, 1080, emptyList(), 50.0, id)

    @Test fun sameGraphSeekKeepsAcknowledgedInputButInvalidatesOldFrameEvidence() {
        val fence=SceneAtlasFrameFence()
        val first=descriptor("same")
        val owner=Any()
        fence.install(first)
        fence.attach(owner,first.generation)
        assertFalse(fence.canReinstallInput(first))
        fence.acknowledgeOutput(owner)
        assertTrue(fence.canReinstallInput(first))
        fence.codecFrame(first.codecFormatId,1920,1080,10,5000,1)
        assertTrue(fence.allows(owner,first.generation,5000,6000))
        val next=InstalledAtlasDescriptor(first.owner,first.sourceLabels,1920,1080,1920,1088,2,
            960,1088,960,1080,emptyList(),50.0,"same",first.generation)
        fence.install(next)
        assertFalse(fence.canReinstallInput(first))
        assertTrue(fence.canReinstallInput(next))
        assertFalse(fence.allows(owner,next.generation,5000,6000))
        fence.detach(owner)
        assertFalse(fence.canReinstallInput(next))
    }

    @Test fun receiverReplacementKeepsItsInputAndUsesTheNewCropForTheFirstMatchingFrame() {
        val fence = SceneAtlasFrameFence()
        val previous = descriptor("old")
        val next = InstalledAtlasDescriptor(previous.owner, listOf("main", "one", "two"), 1920, 1080, 1920, 1088,
            3, 640, 1088, 640, 1080, emptyList(), 50.0, "new", previous.generation)
        val surface = Any()
        val oldScene = previous.scene(960f, 540f, listOf(VideoWindow(1, 0, 0f, 0f, 960f, 540f, 0f)))
        val newScene = next.scene(960f, 540f, listOf(VideoWindow(2, 2, 0f, 0f, 960f, 540f, 0f)))

        fence.install(previous, oldScene)
        assertTrue(fence.attach(surface, previous.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        fence.codecFrame("old", 1920, 1080, 10L, 100_000L, 99_000L)
        assertTrue(fence.allows(surface, previous.generation, 100_000L, 101_000L))

        fence.install(next, newScene, awaitTimeline = true)
        assertFalse(oldScene.sameEncodedAtlasAs(newScene))
        assertTrue(fence.continuesInput(oldScene, newScene))
        assertFalse(fence.ownsScene(oldScene))
        assertTrue(fence.ownsScene(newScene))
        assertFalse(fence.recordSubmission(surface, next.generation, 101_000L))
        fence.codecFrame("old", 1920, 1080, 20L, 200_000L, 199_000L)
        assertFalse(fence.allows(surface, next.generation, 200_000L, 201_000L))
        fence.codecFrame("new", 1920, 1080, 30L, 300_000L, 299_000L)
        assertFalse(fence.confirmTimeline(previous))
        assertFalse(fence.allows(surface, next.generation, 300_000L, 301_000L, oldScene.sourceRevision))
        assertFalse(fence.allows(surface, next.generation, 300_000L, 301_000L, newScene.sourceRevision))
        assertTrue(fence.confirmTimeline(next))
        assertTrue(fence.allows(surface, next.generation, 300_000L, 301_000L, newScene.sourceRevision))
        assertSame(newScene, fence.sceneForSample(oldScene))
        assertFalse(fence.recordSubmission(surface, next.generation, 301_000L, oldScene.sourceRevision))
        assertTrue(fence.recordSubmission(surface, next.generation, 301_000L, newScene.sourceRevision))
    }

    @Test fun lateLatchCannotReplaceNewerOutputButResetAllowsSeek() {
        val fence = SceneAtlasFrameFence()
        val atlas = descriptor("archive-grid-1")
        val surface = Any()
        fence.install(atlas)
        fence.attach(surface, atlas.generation)
        fence.acknowledgeOutput(surface)
        fence.codecFrame(atlas.codecFormatId,1920,1080,10,5000,1)
        assertTrue(fence.allows(surface,atlas.generation,5000,6000))
        assertTrue(fence.recordSubmission(surface,atlas.generation,6000))
        assertFalse(fence.allows(surface,atlas.generation,5000,5500))
        fence.clearFrames()
        fence.codecFrame(atlas.codecFormatId,1920,1080,5,4000,1)
        assertTrue(fence.allows(surface,atlas.generation,4000,5500))
    }

    @Test fun everyUniqueScheduledReleaseCanDrawWhenOffscreenDecoderLatchesEarly() {
        val fence = SceneAtlasFrameFence()
        val atlas = descriptor("archive-grid-1")
        val surface = Any()
        fence.install(atlas)
        fence.attach(surface, atlas.generation)
        fence.acknowledgeOutput(surface)
        repeat(250) { frame ->
            val ptsUs = frame * 20_000L
            val latch = 9_000_000_000L + ptsUs * 1000L
            val release = latch + 65_000_000L
            fence.codecFrame(atlas.codecFormatId, 1920, 1080, ptsUs, release, latch - 1)
            assertFalse(fence.allows(surface, atlas.generation, ptsUs * 1000L, latch))
            assertTrue(fence.allows(surface, atlas.generation, release, latch))
            assertTrue(fence.recordSubmission(surface, atlas.generation, latch))
        }
    }

    @Test fun sameDimensionsAndReusedPtsCannotIdentifyReplacement() {
        val fence = SceneAtlasFrameFence()
        val old = descriptor("archive-grid-1")
        val next = descriptor("archive-grid-2", listOf("onboard", "main"))
        val oldSurface = Any()
        val newSurface = Any()
        fence.install(old)
        assertTrue(fence.attach(oldSurface, old.generation))
        assertTrue(fence.acknowledgeOutput(oldSurface))
        fence.codecFrame("archive-grid-1", 1920, 1080, 10, 100_000, 90_000)
        assertNull(fence.submittedGeneration())
        assertTrue(fence.allows(oldSurface, old.generation, 100_000, 110_000))
        assertFalse(fence.recordSubmission(oldSurface, old.generation, 110_001))
        assertTrue(fence.recordSubmission(oldSurface, old.generation, 110_000))
        assertEquals(old.generation, fence.submittedGeneration() ?: -1L)
        fence.install(next)
        assertNull(fence.submittedGeneration())
        assertFalse(fence.recordSubmission(oldSurface, old.generation, 110_000))
        assertFalse(fence.current(old.generation))
        assertFalse(fence.attach(oldSurface, old.generation))
        assertFalse(fence.allows(oldSurface, next.generation, 100_000, 110_000))
        assertFalse(fence.attach(oldSurface, next.generation))
        assertTrue(fence.attach(newSurface, next.generation))
        assertFalse(fence.acknowledgeOutput(oldSurface))
        assertTrue(fence.acknowledgeOutput(newSurface))
        fence.detach(oldSurface)
        fence.codecFrame("archive-grid-1", 1920, 1080, 10, 200_000, 190_000)
        fence.codecFrame("archive-grid-2", 1920, 1088, 10, 300_000, 290_000)
        assertFalse(fence.allows(newSurface, next.generation, 10_000, 310_000))
        assertFalse(fence.allows(newSurface, next.generation, 200_000, 310_000))
        assertTrue(fence.allows(newSurface, next.generation, 300_000, 310_000))
        assertTrue(fence.recordSubmission(newSurface, next.generation, 310_000))
        assertEquals(next.generation, fence.submittedGeneration() ?: -1L)
    }

    @Test fun rollbackAndRetirementNeverRelabelQueuedOutput() {
        val fence = SceneAtlasFrameFence()
        val old = descriptor("archive-grid-1")
        val next = descriptor("archive-grid-2")
        val surface = Any()
        fence.install(old)
        fence.attach(surface, old.generation)
        fence.acknowledgeOutput(surface)
        fence.codecFrame(old.codecFormatId, 1920, 1080, 10, 100_000, 90_000)
        fence.install(next)
        fence.install(old)
        assertTrue(fence.acknowledgeOutput(surface))
        assertFalse(fence.allows(surface, old.generation, 100_000, 110_000))
        fence.codecFrame(old.codecFormatId, 1920, 1080, 20, 200_000, 190_000)
        assertTrue(fence.allows(surface, old.generation, 200_000, 210_000))
        fence.detach(surface)
        assertFalse(fence.allows(surface, old.generation, 200_000, 210_000))
        fence.install(null)
        assertFalse(fence.attach(Any(), old.generation))
    }

    @Test fun wrongFormatMissingIdentityAndFutureCallbackAreRejected() {
        val fence = SceneAtlasFrameFence()
        val atlas = descriptor("protected-grid-1")
        val surface = Any()
        fence.install(atlas)
        var woke = 0
        fence.attach(surface, atlas.generation) { woke++ }
        fence.codecFrame(null, 1920, 1080, 1, 100_000, 90_000)
        fence.codecFrame(atlas.codecFormatId, 1280, 720, 2, 200_000, 190_000)
        fence.codecFrame(atlas.codecFormatId, 1920, 1080, 3, 300_000, 290_000)
        assertFalse(fence.allows(surface, atlas.generation, 100_000, 110_000))
        assertFalse(fence.allows(surface, atlas.generation, 200_000, 210_000))
        assertFalse(fence.allows(surface, atlas.generation, 300_000, 280_000))
        assertFalse(fence.allows(surface, atlas.generation, 300_000, 310_000))
        assertFalse(fence.acknowledgeOutput(Any()))
        assertTrue(fence.acknowledgeOutput(surface))
        assertTrue(fence.acknowledgeOutput(surface))
        assertEquals(1, woke)
        assertTrue(fence.allows(surface, atlas.generation, 300_000, 310_000))
    }

    @Test fun seekOrDecoderResetRetiresSubmissionAndLegacyGenerationCannotBypassAtlas() {
        val fence = SceneAtlasFrameFence()
        val atlas = descriptor("archive-grid-1")
        val surface = Any()
        fence.install(atlas)
        assertFalse(fence.current(0))
        assertFalse(fence.attach(Any(), 0))
        assertFalse(fence.allows(null, 0, 100_000, 110_000))
        assertFalse(fence.recordSubmission(null, 0, 110_000))
        assertTrue(fence.attach(surface, atlas.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        fence.codecFrame(atlas.codecFormatId, 1920, 1080, 10, 100_000, 90_000)
        assertTrue(fence.allows(surface, atlas.generation, 100_000, 110_000))
        assertTrue(fence.recordSubmission(surface, atlas.generation, 110_000))
        fence.clearFrames()
        assertNull(fence.submittedGeneration())
        assertFalse(fence.recordSubmission(surface, atlas.generation, 110_000))
        assertFalse(fence.allows(surface, atlas.generation, 100_000, 110_000))
        fence.codecFrame(atlas.codecFormatId, 1920, 1080, 20, 200_000, 190_000)
        assertTrue(fence.allows(surface, atlas.generation, 200_000, 210_000))
        assertTrue(fence.recordSubmission(surface, atlas.generation, 210_000))
    }

    @Test fun compatibleLabelPublicationKeepsTheLiveDecoderInputAndItsReceipts() {
        val old = descriptor("archive-grid-1")
        val next = InstalledAtlasDescriptor(old.owner, listOf("main", "new-camera"), 1920, 1080, 1920, 1088, 2,
            960, 1088, 960, 1080, emptyList(), 50.0, old.codecFormatId, old.generation)
        val fence = SceneAtlasFrameFence()
        val surface = Any()
        fence.install(old)
        fence.attach(surface, old.generation)
        assertFalse(fence.relabelCompatible(old, next, 10L))
        assertTrue(fence.acknowledgeOutput(surface))
        val receipt = mutableListOf<Pair<Long, Long>>()
        fence.observeSplice({}) { pts, callback -> receipt += pts to callback; true }
        fence.codecFrame(old.codecFormatId, 1920, 1080, 10, 100_000, 90_000)
        assertTrue(fence.allows(surface, old.generation, 100_000, 110_000))
        assertTrue(receipt.isEmpty())
        assertTrue(fence.recordSubmission(surface, old.generation, 110_000))
        assertEquals(listOf(10L to 90_000L), receipt)
        assertTrue(fence.relabelCompatible(old, next, 10L))
        assertTrue(fence.attachedTo(surface, next))
        assertSame(next, fence.installedDescriptor())
        assertEquals(1L, fence.submittedFrameCount())
        fence.codecFrame(old.codecFormatId, 1920, 1080, 4L, 120_000, 115_000)
        assertFalse(fence.allows(surface, next.generation, 120_000, 125_000))
        fence.clearFrames()
        fence.codecFrame(old.codecFormatId, 1920, 1080, 5L, 130_000, 128_000)
        assertFalse(fence.allows(surface, next.generation, 130_000, 135_000))
    }

    @Test fun cancelledLatchAndRetiredSurfaceCannotAuthorizeAnAdaptiveRetry() {
        val fence = SceneAtlasFrameFence()
        val previous = descriptor("archive-grid-1")
        val target = InstalledAtlasDescriptor(previous.owner, listOf("main"), 960, 1080, 960, 1088,
            1, 960, 1088, 960, 1080, emptyList(), 50.0, "archive-grid-2", previous.generation)
        val surface = Any()
        fence.install(previous)
        assertTrue(fence.attach(surface, previous.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        val windows = listOf(VideoWindow(1,0,0f,0f,960f,540f,1f))
        val old = previous.scene(960f,540f,windows)
        val next = target.scene(960f,540f,windows)
        assertTrue(fence.stageAdaptive(previous, target, next, 20L))
        fence.codecFrame(target.codecFormatId,960,1080,30L,300_000L,290_000L)
        assertTrue(fence.allows(surface,previous.generation,300_000L,310_000L))
        assertSame(next,fence.sceneForSample(old))
        assertFalse(fence.allows(surface,previous.generation,301_000L,315_000L))
        assertFalse(fence.recordSubmission(surface,previous.generation,310_000L))
        assertTrue(fence.allows(surface,previous.generation,300_000L,316_000L))
        assertTrue(fence.recordSubmission(surface,previous.generation,316_000L))
        fence.cancelAdaptive()
        assertNull(fence.installedSubmissionUs(previous))
        assertNull(fence.submittedGeneration())
        assertSame(old,fence.sceneForSample(old))
        assertTrue(fence.stageAdaptive(previous,target,next,20L))
        assertFalse(fence.recordSubmission(surface,previous.generation,316_000L))
        assertFalse(fence.allows(surface,previous.generation,300_000L,320_000L))
        assertNull(fence.publishAdaptive("archive-grid-2",30L))
        val splice = app.grandvisor.tiled.ArchiveVideoSplice<Any> { 5L }
        val source = Any()
        assertTrue(splice.arm(app.grandvisor.tiled.ArchiveVideoSplice.Spec(source,1,20L,100L,setOf(0),true)))
        assertSame(source,splice.claimBoundary(1))
        splice.opened(source,1,350_000L)
        fence.observeSplice({ splice.invalidateSubmission(source) },splice::submitted)
        // This swap predates the claimed source. It cannot pin the first PTS.
        fence.codecFrame(target.codecFormatId,960,1080,35L,350_000L,340_000L)
        assertTrue(fence.allows(surface,previous.generation,350_000L,360_000L))
        assertTrue(fence.recordSubmission(surface,previous.generation,360_000L))
        assertNull(splice.firstSubmission(source))
        assertFalse(fence.submittedAdaptiveFrame("archive-grid-2",35L))
        assertFalse(fence.stagedSubmission(surface,next,360_000L,35L))
        fence.codecFrame(target.codecFormatId,960,1080,40L,400_000L,390_000L)
        assertTrue(fence.allows(surface,previous.generation,400_000L,410_000L))
        assertTrue(fence.recordSubmission(surface,previous.generation,410_000L))
        assertFalse(fence.stagedSubmission(Any(),next,410_000L,40L))
        assertFalse(fence.stagedSubmission(surface,next,410_000L,39L))
        assertFalse(fence.stagedSubmission(surface,old,410_000L,40L))
        assertTrue(fence.stagedSubmission(surface,next,410_000L,40L))
        assertEquals(40L,splice.firstSubmission(source))
        assertNull(fence.installedSubmissionUs(target))
        splice.invalidateSubmission(Any())
        assertEquals(40L,splice.firstSubmission(source))
        fence.detach(surface)
        assertNull(splice.firstSubmission(source))
        assertFalse(splice.cancelBeforeRead(source))
        val replacement=Any()
        assertTrue(fence.attach(replacement,previous.generation))
        assertTrue(fence.acknowledgeOutput(replacement))
        assertSame(old,fence.sceneForSample(old))
        assertNull(fence.publishAdaptive("archive-grid-2",40L))
        fence.codecFrame(target.codecFormatId,960,1080,50L,500_000L,490_000L)
        assertTrue(fence.allows(replacement,previous.generation,500_000L,510_000L))
        assertTrue(fence.recordSubmission(replacement,previous.generation,510_000L))
        assertEquals(50L,splice.firstSubmission(source))
        assertSame(target,fence.publishAdaptive("archive-grid-2",requireNotNull(splice.firstSubmission(source))))
        assertFalse(fence.stagedSubmission(replacement,next,510_000L,50L))
        fence.clearFrames()
        assertNotNull(splice.publish(source))
    }

    @Test fun adaptiveShrinkUsesNewCoordinatesOnFirstNewImageWithoutChangingSurface() {
        val fence = SceneAtlasFrameFence()
        val previous = descriptor("archive-grid-1")
        val target = InstalledAtlasDescriptor(previous.owner, listOf("main"), 960, 1080, 960, 1088,
            1, 960, 1088, 960, 1080, emptyList(), 50.0, "archive-grid-2", previous.generation)
        val surface = Any()
        fence.install(previous)
        assertTrue(fence.attach(surface, previous.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        val windows = listOf(VideoWindow(1,0,0f,0f,960f,540f,1f))
        val old = previous.scene(960f,540f,windows)
        val next = target.scene(960f,540f,windows)
        assertTrue(fence.stageAdaptive(previous, target, next, 20L))
        var published = 0L
        fence.observeSplice({}) { pts, _ -> published = pts; true }
        fence.codecFrame(previous.codecFormatId,1920,1080,10L,100_000L,90_000L)
        assertTrue(fence.allows(surface, previous.generation,100_000L,110_000L))
        assertSame(old,fence.sceneForSample(old))
        assertTrue(fence.recordSubmission(surface, previous.generation,110_000L))
        assertEquals(0L,published)
        // The old stream can cross the requested boundary if preparation misses.
        fence.codecFrame(previous.codecFormatId,1920,1080,21L,150_000L,140_000L)
        assertTrue(fence.allows(surface, previous.generation,150_000L,160_000L))
        assertTrue(fence.recordSubmission(surface, previous.generation,160_000L))
        assertNull(fence.publishAdaptive("archive-grid-2",21L))
        fence.codecFrame(target.codecFormatId,1920,1080,20L,200_000L,190_000L)
        assertFalse(fence.allows(surface, previous.generation,200_000L,210_000L))
        fence.codecFrame(target.codecFormatId,960,1080,30L,300_000L,290_000L)
        assertTrue(fence.allows(surface, previous.generation,300_000L,310_000L))
        assertSame(next, fence.sceneForSample(old))
        assertTrue(fence.recordSubmission(surface, previous.generation,310_000L))
        assertEquals(30L,published)
        assertTrue(fence.submittedAdaptiveFrame("archive-grid-2", 30L))
        assertFalse(fence.submittedAdaptiveFrame("archive-grid-1", 30L))
        assertFalse(fence.submittedAdaptiveFrame("archive-grid-2", 31L))
        assertEquals("archive-grid-2", fence.expectedOutputFormat("archive-grid-2"))
        assertEquals("archive-grid-1", fence.expectedOutputFormat("stale"))
        assertFalse(fence.continuesInput(old,next))
        assertSame(target, fence.publishAdaptive("archive-grid-2", published))
        assertTrue(fence.continuesInput(old,next))
        assertFalse(fence.continuesInput(next,old))
        assertSame(next, fence.sceneForSample(old))
        assertTrue(fence.attachedTo(surface, target))
        assertFalse(fence.allows(surface, previous.generation,100_000L,320_000L))
        fence.clearFrames()
        // A codec reset alone cannot roll back the active format's floor.
        fence.codecFrame(target.codecFormatId,960,1080,10L,400_000L,390_000L)
        assertFalse(fence.allows(surface,target.generation,400_000L,410_000L))
        assertFalse(fence.rebasePublished("archive-grid-1"){ error("wrong owner") })
        assertFalse(fence.rebasePublished("archive-grid-2"){ false })
        assertFalse(fence.allows(surface,target.generation,400_000L,410_000L))
        assertTrue(fence.rebasePublished("archive-grid-2"){ true })
        assertFalse(fence.allows(surface,target.generation,400_000L,410_000L))
        fence.codecFrame(target.codecFormatId,960,1080,10L,500_000L,490_000L)
        assertTrue(fence.allows(surface,target.generation,500_000L,510_000L))
        assertTrue(fence.recordSubmission(surface,target.generation,510_000L))
    }

    @Test fun regressingReleaseClockIsNotRegressingVideo() {
        val atlas=descriptor("archive-grid-1")
        val owner=Any()
        val fence=SceneAtlasFrameFence()
        fence.install(atlas)
        fence.attach(owner,atlas.generation)
        fence.acknowledgeOutput(owner)
        fun frame(pts:Long,release:Long,latch:Long):Boolean {
            fence.codecFrame(atlas.codecFormatId,1920,1080,pts,release,latch-1)
            return fence.allows(owner,atlas.generation,release,latch) &&
                fence.recordSubmission(owner,atlas.generation,latch)
        }
        assertTrue(frame(10_000,4_000_000,5_000_000))
        assertTrue(frame(30_000,3_240_150,6_000_000))
        assertFalse(frame(20_000,7_000_000,8_000_000))
        fence.clearFrames()
        assertTrue(frame(20_000,9_000_000,10_000_000))
    }

    @Test fun rapidResizesKeepOneSurfaceAndRequireFreshSubmissionAfterCodecReset() {
        val owner = Any()
        val surface = Any()
        val fence = SceneAtlasFrameFence()
        val route = app.grandvisor.tiled.ArchiveVideoSplice<Any> { 1L }
        fun atlas(n:Int, revision:Int, generation:Long?) = InstalledAtlasDescriptor(
            owner, listOf("main","VER","HAM","HAD","a","b","c","d").take(n),
            960*n,540,960*n,544,n,960,544,960,540,emptyList(),50.0,"grid-$revision",generation)
        fun scene(a:InstalledAtlasDescriptor) = a.scene(1920f,1080f,a.sourceLabels.indices.map {
            VideoWindow(it+1,it,0f,0f,960f,540f,it.toFloat())
        })
        var installed=atlas(1,0,null)
        val generation=installed.generation
        fence.install(installed)
        assertTrue(fence.attach(surface,generation))
        assertTrue(fence.acknowledgeOutput(surface))
        var previous:Any?=null
        for ((index,count) in listOf(4,2,4,8,1,8,5,1,3,4,3,1).withIndex()) {
            val group=index+1
            val pts=group*1_000_000L
            val next=atlas(count,group,generation)
            val picture=scene(next)
            val source=Any()
            val spec=app.grandvisor.tiled.ArchiveVideoSplice.Spec(
                source,group,pts,pts+1_000_000L,setOf(0),true)
            assertTrue(route.arm(spec))
            assertTrue(fence.stageAdaptive(installed,next,picture,pts))
            assertFalse(route.arm(spec.copy(source=Any())))
            assertSame(source,route.claimBoundary(group))
            route.opened(source,group,pts*1000L-5000)
            fence.observeSplice({ route.invalidateSubmission(source) },route::submitted)
            fun submit(at:Long) {
                val release=at*1000L
                fence.codecFrame(next.codecFormatId,next.displayWidth,next.displayHeight,at,release,release-1000)
                assertTrue(fence.allows(surface,generation,release,release+1000))
                assertSame(picture,fence.sceneForSample(scene(installed)))
                assertTrue(fence.recordSubmission(surface,generation,release+1000))
                assertEquals(at,route.firstSubmission(source))
            }
            submit(pts)
            if (index%2==0) {
                fence.clearFrames()
                assertNull(route.firstSubmission(source))
                assertNull(fence.publishAdaptive(checkNotNull(next.codecFormatId),pts))
                submit(pts+20_000)
            }
            val first=checkNotNull(route.firstSubmission(source))
            assertSame(next,fence.publishAdaptive(checkNotNull(next.codecFormatId),first))
            assertSame(previous,checkNotNull(route.publish(source)).retiredSource)
            assertSame(source,route.active())
            assertSame(next,fence.installedDescriptor())
            assertEquals(count,next.encodedSlots)
            installed=next
            previous=source
        }
    }
}
