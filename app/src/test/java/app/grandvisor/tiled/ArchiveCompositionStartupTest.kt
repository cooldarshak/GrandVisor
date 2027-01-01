package app.grandvisor.tiled

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ArchiveCompositionStartupTest {
    @Test fun build199RetainsTheIndexForReplacementBatchesAndShortDirectorReads() {
        val parent = 1_537_920_000L
        val clock = ArchiveStartupClock(1_536_531,1f,true,upcomingCameraChange=true,
            incumbentLabels=setOf("main","a","b","c","d"),queuedParentsUs=listOf(parent),
            rendererReadUs=1_536_840_000L,recentReadMs=818L,programmeBufferMs=16_748L,
            ordinaryRecovery=true,programmeFrameRate=50.0)
        val replacement=listOf("main","e","b","f","g")
        assertTrue(preferCompleteCameraEdit(clock,replacement,parent))
        assertFalse(preferCompleteCameraEdit(clock.copy(advancing=false),replacement,parent))
        assertFalse(preferCompleteCameraEdit(clock,clock.incumbentLabels.toList(),parent))
        val director=clock.copy(incumbentLabels=setOf("main"),positionMs=1_536_971,recentReadMs=316)
        val pair=listOf("main","a")
        assertTrue(preferCompleteCameraEdit(director,pair,parent))
        assertFalse(preferCompleteCameraEdit(director.copy(ordinaryRecovery=false),pair,parent))
        assertFalse(preferCompleteCameraEdit(director.copy(positionMs=1_536_531),pair,parent))
        assertFalse(preferCompleteCameraEdit(director.copy(queuedParentsUs=emptyList()),pair,parent))
    }

    @Test fun build199RechecksOnlyAnApproachingWindowThenRequiresOrdinaryAdmission() {
        val cut=1_756_800_000L
        val sample=ArchiveStartupClock(1_753_708L,1f,true,upcomingCameraChange=true,
            queuedParentsUs=listOf(cut),rendererReadUs=1_754_280_000L,programmeFrameRate=50.0,
            ordinaryRecovery=true,programmeBufferMs=31_891L,incumbentLabels=setOf("main"))
        fun opens(c:ArchiveStartupClock)=priorWindowOpensInUs(c,cut)
        fun lane(c:ArchiveStartupClock,hits:Set<Int> = setOf(0),busy:Int=0)=
            priorCameraLane(c,cut,listOf("main","driver"),listOf(1080,540),hits,0,busy)
        assertEquals(572_000L,opens(sample))
        assertEquals(10_000L,opens(sample.copy(positionMs=cut/1_000L-2_530L)))
        assertNull(lane(sample))
        val next=sample.copy(positionMs=sample.positionMs+600L,rendererReadUs=sample.rendererReadUs+600_000L)
        assertNull(opens(next))
        assertEquals(1,lane(next))
        assertNull(lane(next,emptySet()))
        assertNull(lane(next,busy=1))
        assertNull(opens(sample.copy(positionMs=sample.positionMs-29L)))
        assertNull(opens(sample.copy(queuedParentsUs=emptyList())))
        assertNull(opens(sample.copy(programmeBufferMs=12_699L)))
        assertNull(opens(sample.copy(rendererReadUs=cut-871_999L)))
        assertNull(opens(sample.copy(reservedThroughUs=cut)))
        assertNull(opens(sample.copy(speed=2f)))
        assertNull(opens(sample.copy(advancing=false)))
        assertNull(opens(sample.copy(ordinaryRecovery=false)))
    }

    @Test fun build199LocalIndexGetsTimeOnlyFromRetainedPairAndNeverExtendsNetworkBudget() {
        val cut=1_722_240_000L
        val sample=ArchiveStartupClock(cut/1_000L-948L,1f,true,upcomingCameraChange=true,
            queuedParentsUs=listOf(cut),rendererReadUs=cut-360_000L,programmeFrameRate=50.0,
            ordinaryRecovery=true,programmeBufferMs=50_867L)
        fun proof(c:ArchiveStartupClock=sample,lanes:Int=2,heat:Boolean=true,reads:Int=0)=
            priorLocalProofMs(c,cut,lanes,heat,reads)
        assertEquals(140L,proof())
        assertEquals(140L,proof(sample.copy(positionMs=cut/1_000L-1_822L,rendererReadUs=cut-1_500_000L)))
        assertEquals(145L,priorCompletionBudgetMs(sample,cut,true,0))
        assertEquals(85L,proof(lanes=3))
        assertEquals(85L,proof(sample.copy(programmeBufferMs=17_999L)))
        assertEquals(85L,proof(sample.copy(positionMs=cut/1_000L-899L)))
        assertEquals(85L,proof(sample.copy(rendererReadUs=cut-349_999L)))
        assertEquals(0L,proof(heat=false))
        assertEquals(0L,proof(reads=1))
        assertEquals(0L,proof(sample.copy(queuedParentsUs=emptyList())))
        assertEquals(0L,proof(sample.copy(reservedThroughUs=cut)))
    }

    @Test fun edit88NeedsExactPublisherAndIndependentProgrammeMargins() {
        assertEquals(325L,priorPublisherBudgetMs(205,true,1645,1320000,24684))
        assertEquals(205L,priorPublisherBudgetMs(205,false,1645,1320000,24684))
        assertEquals(205L,priorPublisherBudgetMs(205,true,1599,1320000,24684))
        assertEquals(205L,priorPublisherBudgetMs(205,true,1645,1299999,24684))
        assertEquals(205L,priorPublisherBudgetMs(205,true,1645,1320000,17999))
        assertEquals(0L,priorPublisherBudgetMs(0,true,1645,1320000,24684))
    }

    @Test fun edit32OnlyExtendsTheAdvancingTransferInsideARevalidatedTimeBudget() {
        assertEquals(71L, priorBodyGraceMs(205, 129, 205, true))
        assertEquals(80L, priorBodyGraceMs(205, 120, 205, true))
        assertEquals(15L, priorBodyGraceMs(205, 129, 100, true))
        assertEquals(0L, priorBodyGraceMs(205, 129, 85, true))
        assertEquals(0L, priorBodyGraceMs(205, 129, 205, false))
        assertEquals(0L, priorBodyGraceMs(205, 129, 0, true))
        assertEquals(0L, priorBodyGraceMs(205, 205, 205, true))
        assertEquals(0L, priorBodyGraceMs(205, 209, 205, true))
        assertEquals(0L, priorBodyGraceMs(0, 0, 205, true))
        assertEquals(0L, priorBodyGraceMs(205, -1, 205, true))
    }

    @Test fun group260CanBeIndexedOnlyInTheEmptyCandidateBefore261Opens() {
        // #175 trace 31. Five cache hits and three aligned GOPs, but
        // the old guard demanded that the next group already be pinned.
        val proof = CameraPriorIndex(260, 0, beforeSuccessor = 261, network = "wifi")
        fun mayStore(permit: CameraPriorIndex = proof, target: Int = 260, epoch: Long = 0,
                     scope: String? = "wifi", prepared: Int? = null, pinned: Boolean = false,
                     privateOwner: Boolean = true, count: Int = 0, bytes: Long = 0L, size: Long = 5_065_902L) =
            permit.canStore(target, epoch, scope, prepared, pinned, privateOwner, count, bytes, size)
        assertTrue(mayStore())
        assertFalse(mayStore(CameraPriorIndex(260, 0, 262, "wifi")))
        assertFalse(mayStore(target = 259))
        assertFalse(mayStore(epoch = 1))
        assertFalse(mayStore(scope = null))
        assertFalse(mayStore(scope = "cell"))
        assertFalse(mayStore(prepared = 261))
        assertFalse(mayStore(privateOwner = false))
        assertFalse(mayStore(count = 1))
        assertFalse(mayStore(bytes = 1L))
        assertFalse(mayStore(size = 0L))
        assertFalse(mayStore(size = Long.MAX_VALUE))
        val later = CameraPriorIndex(260, 0, beforeSuccessor = null, network = "wifi")
        assertFalse(mayStore(later))
        assertFalse(mayStore(later, prepared = 261))
        assertFalse(mayStore(later, prepared = 260, pinned = true))
        assertTrue(mayStore(later, prepared = 261, pinned = true, count = 1, bytes = 2_000L))
        assertFalse(mayStore(later, prepared = 261, pinned = true, count = ArchiveBufferPolicy.RETAINED_SEGMENTS))
        assertFalse(mayStore(later, prepared = 261, pinned = true, bytes = Long.MAX_VALUE))
    }

    @Test fun lateGaslyReadRetainsTheTwoRemainingCutsAndOnlyReclaimsLocalMedia() {
        val start = 1_468_800_000L
        val end = start + 5_760_000L
        val clock = ArchiveStartupClock(1_467_938L, 1f, true, upcomingCameraChange = true,
            queuedCutsUs = listOf(start + 1_920_000L, start + 3_840_000L),
            queuedParentsUs = listOf(start,end), rendererReadUs = 1_468_500_000L,
            recentReadMs = 2310, programmeBufferMs = 30_000, ordinaryRecovery = true, programmeFrameRate = 50.0)
        assertTrue(protectInnerCameraCuts(clock,start,end))
        assertFalse(protectInnerCameraCuts(clock.copy(queuedCutsUs = listOf(start,end)),start,end))
        assertFalse(protectInnerCameraCuts(clock.copy(speed = 2f),start,end))
        assertFalse(protectInnerCameraCuts(clock.copy(recentReadMs = 40),start,end))
        val late = clock.copy(positionMs = 1_469_774L, rendererReadUs = 1_470_360_000L)
        assertTrue(reclaimPriorIndex(late,start,end))
        assertFalse(reclaimPriorIndex(late.copy(reservedThroughUs = start + 3_840_000L),start,end))
        assertFalse(reclaimPriorIndex(late.copy(rendererReadUs = start + 3_840_000L),start,end))
        assertEquals(0L,priorCompletionBudgetMs(late,end,true,0))
        assertEquals(85L,priorCompletionBudgetMs(late,end,true,0,pinnedLocalOnly=true))
        assertEquals(0L,priorCompletionBudgetMs(late,end,true,1,pinnedLocalOnly=true))
    }

    @Test fun consecutiveBottasEditCanOverlapOnlyTheAdjacentReservedGopWhenTheProgrammeIsIdle() {
        val cut = 2_407_680_000L
        val reserved = 2_405_760_000L
        val clock = ArchiveStartupClock(2_404_860L, 1f, true, upcomingCameraChange = true,
            queuedParentsUs = listOf(cut), rendererReadUs = 2_405_400_000L,
            programmeFrameRate = 50.0, programmeBufferMs = 20_099L, ordinaryRecovery = true,
            incumbentLabels = setOf("main", "a", "b", "c", "d"), reservedThroughUs = reserved)
        fun lane(c: ArchiveStartupClock = clock, reads: Int = 0) =
            priorCameraLane(c, cut, listOf("main", "a", "b", "c", "d", "77"),
                listOf(360, 270, 270, 270, 270, 270), (0..4).toSet(), 0, reads)
        assertNull(lane(reads = 1))
        assertEquals(5, lane(clock.copy(positionMs = clock.positionMs + 205)))
        assertNull(lane(clock.copy(reservedThroughUs = -1L)))
        assertNull(lane(clock.copy(reservedThroughUs = cut)))
        assertNull(lane(clock.copy(reservedThroughUs = reserved - 1)))
        assertNull(lane(clock.copy(positionMs = cut / 1000L - 3841L)))
        fun budget(c: ArchiveStartupClock = clock, deferred: Boolean = true) =
            priorCompletionBudgetMs(c, cut, true, 0, deferredByProgramme = deferred)
        assertEquals(205L, budget(deferred = false))
        assertEquals(325L, budget())
        assertEquals(205L, budget(clock.copy(programmeBufferMs = 17_999L)))
        assertEquals(205L, budget(clock.copy(rendererReadUs = cut - 1_299_999L)))
        assertEquals(205L, budget(clock.copy(positionMs = cut / 1_000L - 1_699L)))
        val demand = ArchiveBufferPolicy.NativeDemand(clock.positionMs, 20_099L, 1f, true, 0L)
        assertTrue(priorOverlapEligible(demand, 0L, cut, clock.rendererReadUs, reserved))
        assertFalse(priorOverlapEligible(demand, 0L, cut, clock.rendererReadUs))
    }

    @Test fun completedPriorCanUseOnlyTheRemainingPinnedBudgetAndNeverWaitOnTheNetwork() {
        val cut = 4_711_680_000L
        val clock = ArchiveStartupClock(cut / 1_000L - 496L, 1f, true,
            upcomingCameraChange = true, queuedParentsUs = listOf(cut), rendererReadUs = cut - 180_000L,
            programmeFrameRate = 50.0, programmeBufferMs = 16_000L, ordinaryRecovery = true)
        fun local(c: ArchiveStartupClock = clock) = priorCompletionBudgetMs(c, cut, true, 0, pinnedLocalOnly = true)
        assertEquals(0L, priorCompletionBudgetMs(clock, cut, true, 0))
        assertEquals(30L, local())
        assertEquals(0L, local(clock.copy(rendererReadUs = cut - 174_000L)))
        assertEquals(0L, local(clock.copy(programmeBufferMs = 12_000L)))
        assertEquals(0L, local(clock.copy(reservedThroughUs = cut)))
        assertEquals(0L, local(clock.copy(queuedParentsUs = emptyList())))
        assertEquals(0L, local(clock.copy(positionMs = cut / 1_000L - 360L)))
        assertEquals(0L, priorCompletionBudgetMs(clock, cut, false, 0, pinnedLocalOnly = true))
        assertEquals(0L, priorCompletionBudgetMs(clock, cut, true, 1, pinnedLocalOnly = true))
    }

    @Test fun priorOverlapAgesThePlayheadAndRequiresRealReserveAndAnUnreadCut() {
        val clock = ArchiveBufferPolicy.NativeDemand(1_000L, 12_500L, 1f, true, 0L)
        fun checkClock(sample: ArchiveBufferPolicy.NativeDemand = clock, age: Long = 500L,
                       cut: Long = 2_100_000L, renderer: Long = 1_800_000L) =
            priorOverlapEligible(sample, age, cut, renderer)
        assertTrue(checkClock())
        assertFalse(checkClock(age = 501L))
        assertFalse(checkClock(renderer = 1_800_001L))
        assertFalse(checkClock(renderer = -1L))
        assertFalse(checkClock(cut = 4_020_001L))
        assertFalse(checkClock(clock.copy(bufferedMs = 12_499L)))
        assertFalse(checkClock(clock.copy(advancing = false)))
        assertFalse(checkClock(clock.copy(speed = 1.5f)))
    }

    @Test fun ordinaryCameraEditsKeepInnerCutsOnlyWithTimeToCompleteTheParent() {
        val parent = 2_113_920_000L
        val clock = ArchiveStartupClock(2_112_627L, 1f, true, upcomingCameraChange = true,
            queuedCutsUs = listOf(parent + 1_920_000L, parent + 3_840_000L),
            queuedParentsUs = listOf(parent), recentReadMs = 518L,
            programmeBufferMs = 51_794L, incumbentLabels = setOf("main"))
        fun full(sample: ArchiveStartupClock, labels: List<String> = listOf("main","new")) =
            preferIndexedCameraParent(sample, parent, parent+5_760_000L, labels)
        assertTrue(full(clock))
        assertFalse(full(clock.copy(positionMs = 2_113_300L)))
        assertFalse(full(clock.copy(recentReadMs = 0L)))
        assertFalse(full(clock.copy(recentReadMs = 1_200L)))
        assertFalse(full(clock.copy(queuedCutsUs = listOf(parent, parent+5_760_000L))))
        assertFalse(full(clock.copy(programmeBufferMs = 4_000L)))
        assertFalse(full(clock, listOf("main","new","more")))
        val pair = listOf("main","new","more")
        val timed = clock.copy(ordinaryRecovery = true, programmeFrameRate = 50.0, positionMs = parent / 1000L - 1850)
        assertTrue(full(timed, pair))
        assertFalse(full(timed.copy(positionMs = timed.positionMs + 1), pair))
        assertFalse(full(timed.copy(ordinaryRecovery = false), pair))
        assertFalse(full(timed.copy(programmeFrameRate = 30.0), pair))
        assertFalse(full(timed, listOf("main","new","new")))
    }

    @Test fun build167DoesNotLoseBothInnerCutsOfTheAlbonParentBeforeGasly() {
        val start = 2_113_920_000L
        val end = start + 5_760_000L
        val clock = ArchiveStartupClock(2_112_004L, 1f, true, upcomingCameraChange = true,
            programmeBufferMs = 51_794L, rendererReadUs = 2_112_604_000L, queuedParentsUs = listOf(start))
        assertTrue(progressiveMovingParentEligible(clock, start, end))
        assertFalse(progressiveMovingParentEligible(clock.copy(previousKeyframeTrial = true), start, end))
        val position = 2_114_409_000L
        val cuts = listOf(start + 1_920_000L, start + 3_840_000L)
        fun candidate(read: Long, queued: List<Long> = cuts) =
            ArchiveCameraChange.indexedCut(queued, null, position, start, end, 1f, false, read)
        assertNull(candidate(position, emptyList()))
        assertEquals(5_271_000L, end - position)
        assertEquals(1_431_000L, requireNotNull(candidate(position + 300_000L)) - position)
        assertEquals(cuts.last(), candidate(cuts.first()))
        assertNull(candidate(cuts.last()))
    }

    @Test fun incomingPriorReadRequiresResidentIncumbentsAndHealthyProgramme() {
        val cut = 2_113_920_000L
        val clock = ArchiveStartupClock(2_112_004L, 1f, true, upcomingCameraChange = true,
            queuedParentsUs = listOf(cut), rendererReadUs = 2_112_304_000L,
            programmeFrameRate = 50.0, programmeBufferMs = 51_794L,
            incumbentLabels = setOf("main", "a"), previousKeyframeTrial = true)
        fun lane(sample: ArchiveStartupClock = clock, hits: Set<Int> = setOf(0, 2),
                 height: Int = 270, heat: Int = 0, reads: Int = 0) =
            priorCameraLane(sample, cut, listOf("main", "new", "a"), listOf(1080, height, 270),
                hits, heat, reads)
        assertEquals(1, lane())
        assertNull(lane(clock.copy(previousKeyframeTrial = false)))
        assertEquals(1, lane(clock.copy(previousKeyframeTrial = false, ordinaryRecovery = true)))
        assertNull(lane(clock.copy(previousKeyframeTrial = false, ordinaryRecovery = true), reads = 1))
        assertNull(lane(clock.copy(queuedParentsUs = emptyList())))
        assertNull(lane(clock.copy(advancing = false)))
        assertNull(lane(clock.copy(incumbentLabels = setOf("main"))))
        assertNull(lane(clock.copy(programmeBufferMs = 11_999)))
        assertNull(lane(clock.copy(programmeFrameRate = 30.0)))
        assertNull(lane(clock.copy(rendererReadUs = cut - 200_000)))
        assertNull(lane(clock.copy(positionMs = cut / 1000 - 200)))
        assertNull(lane(clock.copy(positionMs = cut / 1000 - 5271)))
        assertNull(lane(hits = setOf(0)))
        assertNull(lane(hits = setOf(2)))
        for (height in listOf(270, 360, 540)) {
            assertEquals(1, lane(height = height))
            assertEquals(1, lane(clock.copy(previousKeyframeTrial = false, ordinaryRecovery = true), height = height))
            assertNull(lane(height = height, reads = 1))
            assertNull(lane(height = height, heat = 3))
            assertNull(lane(height = height, hits = setOf(2)))
        }
        for (height in listOf(-1, 0, 269, 480, 541, 720, 1080)) assertNull(lane(height = height))
        assertNull(lane(heat = 3))
        assertNull(lane(reads = 1))
    }

    @Test fun previousGroupReadCanFinishOnlyInsideThePinnedSuccessorBudget() {
        val cut = 2_217_600_000L
        val clock = ArchiveStartupClock(2_216_505L, 1f, true, upcomingCameraChange = true,
            queuedParentsUs = listOf(cut), rendererReadUs = 2_216_820_000L,
            programmeFrameRate = 50.0, programmeBufferMs = 22_359L, previousKeyframeTrial = true)
        fun budget(sample: ArchiveStartupClock = clock, cool: Boolean = true, reads: Int = 0) =
            priorCompletionBudgetMs(sample, cut, cool, reads)
        assertEquals(205L, budget())
        assertEquals(205L, budget(clock.copy(previousKeyframeTrial = false, ordinaryRecovery = true)))
        assertEquals(0L, budget(clock.copy(previousKeyframeTrial = false)))
        assertEquals(0L, budget(clock.copy(advancing = false)))
        assertEquals(0L, budget(clock.copy(programmeBufferMs = 11_999L)))
        assertEquals(0L, budget(clock.copy(speed = 2f)))
        assertEquals(0L, budget(clock.copy(queuedParentsUs = emptyList())))
        assertEquals(0L, budget(clock.copy(reservedThroughUs = cut)))
        assertEquals(0L, budget(clock.copy(rendererReadUs = cut - 299_999L)))
        assertEquals(90L, budget(clock.copy(rendererReadUs = cut - 305_000L)))
        assertEquals(85L, budget(clock.copy(positionMs = cut / 1000L - 550L)))
        assertEquals(0L, budget(clock.copy(positionMs = cut / 1000L - 549L)))
        assertEquals(0L, budget(cool = false))
        assertEquals(0L, budget(reads = 1))
    }

    @Test fun pairRecoveryCanReadAtMostOneAdditionalOnboardAndNeverTheProgramme() {
        val cut = 2_217_600_000L
        val clock = ArchiveStartupClock(2_216_505L, 1f, true, upcomingCameraChange = true,
            queuedParentsUs = listOf(cut), rendererReadUs = 2_216_820_000L,
            programmeFrameRate = 50.0, programmeBufferMs = 22_359L, ordinaryRecovery = true,
            incumbentLabels = setOf("main", "incumbent"))
        fun lane(hits: Set<Int>) = priorCameraLane(clock, cut, listOf("main", "incumbent", "a", "b"),
            listOf(1080, 540, 540, 270), hits, 0, 0)
        assertEquals(2, lane(setOf(0, 1, 3)))
        assertEquals(3, lane(setOf(0, 1, 2)))
        assertNull(lane(setOf(0, 1)))
        assertNull(lane(setOf(1, 2, 3)))
        assertNull(lane(setOf(0, 2, 3)))
        val old = (0..7).map { "old$it" }
        val ten = old + listOf("a", "b")
        fun full(hits: Set<Int>) = priorCameraLane(clock.copy(incumbentLabels = old.toSet()), cut,
            ten, List(10) { if (it == 0) 1080 else 270 }, hits, 0, 0)
        assertEquals(9, full((0..8).toSet()))
        assertNull(full((0..7).toSet()))
        assertNull(full((1..9).toSet()))
    }

    @Test fun refusalInsideReleaseCallbackStillAllowsUnpublishedCameraRollback() = runBlocking<Unit> {
        val boundary = ClearHandoffBoundary()
        val startup = ArchiveCompositionStartup()
        var restored = false
        var disposed = false
        try {
            startup.start(preflight = { Unit },
                releaseSources = { throw IOException(ArchiveCameraChange.Block.CAPTIONS.detail) },
                replaceHost = { fail("Must not replace the host") },
                restoreSources = { restored = !it }, dispose = { disposed = true })
            fail("Expected an incompatible caption offer")
        } catch (failure: IOException) {
            assertEquals(ArchiveCameraChange.Block.CAPTIONS.detail, failure.message)
        }
        assertTrue(startup.sourceDecodersTouched)
        assertTrue(restored && disposed)
        assertTrue(boundary.canDiscardDraft(true, false, startup.hostReplaced))
        assertFalse(boundary.canDiscardDraft(false, false, false))
        assertFalse(boundary.canDiscardDraft(true, true, false))
        assertFalse(boundary.canDiscardDraft(true, false, true))
        boundary.beginDecoderRelease()
        assertFalse(boundary.canDiscardDraft(true, false, false))
        assertFalse(ClearHandoffBoundary().apply { rejectClaim() }.canDiscardDraft(true, false, false))
    }

    @Test fun savedCamerasWaitForMainPictureAudioAndRefillReserve() {
        assertFalse(archiveStartupCanRestoreCameras(false, true, 1, 12_000, 1f))
        assertFalse(archiveStartupCanRestoreCameras(true, false, 1, 12_000, 1f))
        assertFalse(archiveStartupCanRestoreCameras(true, true, 2, 12_000, 1f))
        assertFalse(archiveStartupCanRestoreCameras(true, true, 1, 1_999, 1f))
        assertFalse(archiveStartupCanRestoreCameras(true, true, 1, 2_999, 1.5f))
        assertTrue(archiveStartupCanRestoreCameras(true, true, 1, 3_000, 1.5f))
    }

    @Test fun programmeStartsWithSavedAudioAndLeavesOptionalCamerasForLater() {
        val cameras = listOf("Driver A", "World feed", "Driver B")
        assertEquals("Driver B", archiveStartupProgramme(cameras, "Driver B") { it == "World feed" })
        assertEquals("World feed", archiveStartupProgramme(cameras, "Unavailable") { it == "World feed" })
        assertEquals("Driver A", archiveStartupProgramme(cameras, null) { false })
        assertNull(archiveStartupProgramme(emptyList<String>(), null) { true })
    }

    @Test fun progressiveCutRequiresUnreadWholeParentAndProgrammeReserve() {
        val clock = ArchiveStartupClock(4_000L, 1f, advancing = true, upcomingCameraChange = true,
            programmeBufferMs = 18_000L, rendererReadUs = 5_700_000L,
            queuedParentsUs = listOf(6_000_000L), queuedCutsUs = listOf(7_000_000L))
        assertTrue(progressiveMovingParentEligible(clock, 6_000_000L, 12_000_000L))
        fun reason(sample: ArchiveStartupClock) = progressiveMovingParentBlock(sample, 6_000_000L, 12_000_000L)
        assertNull(reason(clock))
        assertEquals("RENDERER_READ", reason(clock.copy(rendererReadUs = 6_000_000L)))
        assertEquals("CLOCK", reason(clock.copy(advancing = false)))
        assertEquals("PARENT_NOT_QUEUED", reason(clock.copy(queuedParentsUs = emptyList())))
        assertEquals("PARENT_TOO_CLOSE", reason(clock.copy(positionMs = 5_900L)))
        assertEquals("PROGRAMME_RESERVE", reason(clock.copy(programmeBufferMs = 5_999L)))
        assertFalse(progressiveMovingParentEligible(clock, 7_000_000L, 12_000_000L))
        assertFalse(progressiveMovingParentEligible(clock.copy(rendererReadUs = 6_000_000L), 6_000_000L, 12_000_000L))
        assertEquals("PARENT_RESERVED", reason(clock.copy(reservedThroughUs = 6_000_000L)))
        assertFalse(progressiveMovingParentEligible(clock.copy(programmeBufferMs = 5_999L), 6_000_000L, 12_000_000L))
        assertFalse(progressiveMovingParentEligible(clock.copy(positionMs = 5_900L), 6_000_000L, 12_000_000L))
    }

    @Test fun coldStartWarmsOnlyTheSuccessorNeededToReachTheExistingBufferFloor() {
        assertEquals(348, archiveColdStartupSuccessor(347, 1301, 26_000L, 1f))
        assertNull(archiveColdStartupSuccessor(347, 1301, 2_000_000L, 1f))
        assertNull(archiveColdStartupSuccessor(1301, 1301, 26_000L, 1f))
        assertEquals(348, archiveColdStartupSuccessor(347, 1301, 2_000_000L, 1.5f))
        assertNull(archiveColdStartupSuccessor(347, 1301, 0, 1f))
        assertNull(archiveColdStartupSuccessor(347, 1301, 26_000L, Float.NaN))
    }
    @Test fun supersessionRetainsOnlyExactVisibleSoleIncumbentBeforeHandoff() {
        assertTrue(retainIncumbentDuringSupersession(true,true,1,1,false,false))
        assertFalse(retainIncumbentDuringSupersession(false,true,1,1,false,false))
        assertFalse(retainIncumbentDuringSupersession(true,false,1,1,false,false))
        assertFalse(retainIncumbentDuringSupersession(true,true,0,1,false,false))
        assertFalse(retainIncumbentDuringSupersession(true,true,1,2,false,false))
        assertFalse(retainIncumbentDuringSupersession(true,true,1,1,true,false))
        assertFalse(retainIncumbentDuringSupersession(true,true,1,1,false,true))
    }

    @Test fun frozenClockRequiresExactCurrentGroupWithoutPreviousForecastFallback() {
        val checked=mutableListOf<Long>()
        fun retain(position:Long):Boolean {
            checked+=position
            return position in 1000L..1999L
        }
        assertEquals(1999L,frozenArchiveHandoffPosition(1999L,::retain))
        assertNull(frozenArchiveHandoffPosition(2000L,::retain))
        assertNull(frozenArchiveHandoffPosition(-1L,::retain))
        assertEquals(listOf(1999L,2000L),checked)
        assertEquals(2000L,frozenArchiveHandoffPosition(2000L){it==2000L})
    }

    @Test fun shadowForecastUsesOnlyBoundedRecentObservedCosts() {
        val forecast = ArchiveShadowForecast()
        assertNull(forecast.estimateMs())
        forecast.observe(0)
        forecast.observe(-1)
        assertNull(forecast.estimateMs())
        forecast.observe(1000)
        forecast.observe(8000)
        forecast.observe(2000)
        assertEquals(8000L, forecast.estimateMs())
        forecast.observe(20000)
        assertEquals(12000L, forecast.estimateMs())
        forecast.observe(3000)
        forecast.observe(4000)
        forecast.observe(5000)
        assertEquals(5000L, forecast.estimateMs())
    }

    @Test fun optionalHandoffWarmupOnlyWhenVisibleAdvancingSourceMovedToAnotherSegment() {
        assertTrue(shouldWarmArchiveHandoff(true, true, false, false, 0, 1))
        assertFalse(shouldWarmArchiveHandoff(true, true, false, false, 0, 0))
        assertFalse(shouldWarmArchiveHandoff(false, true, false, false, 0, 1))
        assertFalse(shouldWarmArchiveHandoff(true, false, false, false, 0, 1))
        assertFalse(shouldWarmArchiveHandoff(true, true, true, false, 0, 1))
        assertFalse(shouldWarmArchiveHandoff(true, true, false, true, 0, 1))
        assertFalse(shouldWarmArchiveHandoff(true, true, false, false, -1, 1))
    }
    @Test fun onlyReadyNearBoundaryCanAvoidFrozenCatchup(){
        assertEquals(200L,archiveHandoffBoundaryWaitMs(200,1f,true,false,true,1000))
        assertEquals(0L,archiveHandoffBoundaryWaitMs(351,1f,true,false,true,1000))
        assertEquals(0L,archiveHandoffBoundaryWaitMs(200,1f,true,false,false,1000))
        assertEquals(0L,archiveHandoffBoundaryWaitMs(200,1f,false,false,true,1000))
        assertEquals(0L,archiveHandoffBoundaryWaitMs(200,1f,true,true,true,1000))
        assertEquals(0L,archiveHandoffBoundaryWaitMs(200,1f,true,false,true,100))
    }
    @Test fun startupWarmupTargetsUsefulGroupWithoutSkippingPlayback() {
        assertEquals(132, archiveStartupWarmCandidate(132, 500, 5000, 5760, 1000, 1f, false))
        assertEquals(133, archiveStartupWarmCandidate(132, 500, 1500, 5760, 4500, 1f, false))
        assertNull(archiveStartupWarmCandidate(132, 500, 1500, 5760, 7000, 1f, false))
        assertEquals(133, archiveStartupWarmCandidate(132, 500, 5000, 5760, 1000, 1f, true))
        assertNull(archiveStartupWarmCandidate(500, 500, 200, 0, 1000, 1f, false))
        assertNull(archiveStartupWarmCandidate(132, 500, 1000, 5760, 4500, 1.5f, false))
        assertNull(archiveStartupWarmCandidate(132, 500, 1000, 5760, 0, 1f, false))
    }

    @Test fun optionalWarmupCannotChaseAnExpiringSegment() {
        assertFalse(archiveWarmupFits(2600,5328,1f,false))
        assertFalse(archiveWarmupFits(1700,4188,1f,false))
        assertTrue(archiveWarmupFits(5000,1000,1f,false))
        assertFalse(archiveWarmupFits(1600,1000,1.5f,false))
        assertTrue(archiveWarmupFits(0,0,1f,true))
        assertFalse(archiveWarmupFits(5000,0,1f,false))
        assertFalse(archiveWarmupFits(5000,1000,Float.NaN,false))
    }

    @Test fun coldNativeProofDoesNotCompeteWithAnUnrenderedFallbackOnAnyDevice() {
        assertTrue(deferColdArchiveFallback(true, false, false, false))
        assertFalse(deferColdArchiveFallback(true, false, false, false, visibleSurvivor = true))
        assertFalse(deferColdArchiveFallback(false, false, false, false))
        assertFalse(deferColdArchiveFallback(true, true, false, false))
        assertFalse(deferColdArchiveFallback(true, false, true, false))
        assertFalse(deferColdArchiveFallback(true, false, false, true))
    }

    @Test fun supersededSelectionCannotReleaseOrReplaceDecoder() = runBlocking {
        var disposed = false
        val events = mutableListOf<String>()
        try {
            ArchiveCompositionStartup(stage = { stage, _ -> events += stage }).start(
                preflight = { Unit }, releaseSources = { fail("Obsolete selection released decoder") },
                replaceHost = { fail("Obsolete selection replaced decoder") },
                restoreSources = { fail("Untouched decoder needs no rollback") },
                dispose = { disposed = true },
                validatePrepared = { throw CancellationException("New quality") })
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertTrue(disposed)
        assertEquals(listOf("PREFLIGHT", "VALIDATED", "SUPERSEDED"), events)
    }

    @Test fun cancellationAfterDecoderReleaseRestoresAndDoesNotInstallStaleHost() = runBlocking {
        var released = false
        var restored = false
        try {
            ArchiveCompositionStartup().start(preflight = { Unit },
                releaseSources = { released = true },
                replaceHost = { fail("Stale host") },
                restoreSources = { assertFalse(it); restored = true }, dispose = {},
                validatePrepared = { if (released) throw CancellationException("Superseded") })
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertTrue(restored)
    }

    @Test fun preflightFailureRecordsElapsedTimeWithoutTouchingDecoder() = runBlocking {
        var clock = 0L
        val stages = mutableListOf<Pair<String, Long>>()
        val failure = IOException("network")
        val startup = ArchiveCompositionStartup(stage = { stage, ms -> stages.add(stage to ms) },
            nowNs = { clock })
        try {
            startup.start<Unit>(preflight = { clock = 2_000_000_000L; throw failure },
                releaseSources = { fail("Decoder touched") }, replaceHost = { fail("Host replaced") },
                restoreSources = { fail("No rollback necessary") }, dispose = { fail("No output") })
            fail("Expected preflight failure")
        } catch (error: IOException) { assertSame(failure, error) }
        assertEquals(listOf("PREFLIGHT" to 0L, "PREFLIGHT_FAILED" to 2000L), stages)
        assertFalse(startup.sourceDecodersTouched)
    }

    @Test fun permanentPreflightFailurePreservesPlayingSources() = runBlocking {
        for (reason in listOf("HLS-only offer", "DASH unavailable", "HEVC incompatible", "Fragment alignment failure", "DRM incompatible")) {
            var playingSources = 3
            val startup = ArchiveCompositionStartup()
            try {
                startup.start<Unit>(
                    preflight = { throw IOException(reason) },
                    releaseSources = { playingSources = 0 },
                    replaceHost = { fail("Must not replace a playing source") },
                    restoreSources = { fail("Preflight must not touch sources needing restoration") },
                    dispose = { fail("No output was acquired") },
                )
                fail("Expected failure")
            } catch (expected: IOException) { assertEquals(reason, expected.message) }
            assertEquals(3, playingSources)
            assertFalse(startup.sourceDecodersTouched)
            assertFalse(startup.hostReplaced)
        }
    }

    @Test fun readinessFailureDoesNotRetireExistingDecoder() = runBlocking {
        val startup = ArchiveCompositionStartup()
        val failure = IOException("Replacement audio unavailable")
        var disposed = false
        try {
            startup.start(preflight = { "prepared" },
                beforeRelease = { assertEquals("prepared", it); throw failure },
                releaseSources = { fail("Readiness failed before release") },
                replaceHost = { fail("Unready host installed") },
                restoreSources = { fail("Working decoder unnecessarily retired") },
                dispose = { disposed = true })
            fail("Expected readiness failure")
        } catch (error: IOException) { assertSame(failure, error) }
        assertTrue(disposed)
        assertFalse(startup.sourceDecodersTouched)
        assertFalse(startup.hostReplaced)
    }

    @Test fun selectionSupersededDuringReadinessCannotTouchDecoder() = runBlocking {
        val startup = ArchiveCompositionStartup()
        var current = true
        var disposed = false
        try {
            startup.start(preflight = { Unit },
                beforeRelease = { current = false },
                validatePrepared = { if (!current) throw CancellationException("New selection") },
                releaseSources = { fail("Obsolete selection released decoder") },
                replaceHost = { fail("Obsolete selection installed host") },
                restoreSources = { fail("Untouched decoder needs no rollback") },
                dispose = { disposed = true })
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertTrue(disposed)
        assertFalse(startup.sourceDecodersTouched)
    }

    @Test fun readyRetainedWindowThatAgesDuringPackagingLeavesTheIncumbentPlaying() = runBlocking<Unit> {
        val startup = ArchiveCompositionStartup()
        val candidate = CmafWindowTiming(1_000_000L, 8_000_000L)
        var clockMs = 1_000L
        var disposed = false
        fun ready(timing: CmafWindowTiming) = ArchiveBufferPolicy.rollingPreflightReady(timing, clockMs,
            durationMs = 12_000L, minimumLeadUs = 6_000_000L, speed = 1f, retainProgramme = true)
        val failure = runCatching {
            startup.start(
                preflight = { check(ready(candidate)); candidate },
                beforeRelease = { timing ->
                    clockMs = 1_750L
                    check(ready(timing)) { "Retained programme reserve spent during packaging" }
                },
                releaseSources = { error("Incumbent decoder must not be released") },
                replaceHost = { error("Incumbent host must not be replaced") },
                restoreSources = { error("Incumbent playback must not be restarted") },
                dispose = { disposed = true },
            )
        }.exceptionOrNull()
        assertEquals("Retained programme reserve spent during packaging", failure?.message)
        assertTrue(disposed)
        assertFalse(startup.sourceDecodersTouched)
        assertFalse(startup.hostReplaced)
    }

    @Test fun releasesOnlyAfterPreparedOutputThenStartsTheHost() = runBlocking {
        val events = mutableListOf<String>()
        ArchiveCompositionStartup().start(
            preflight = { events += "validated"; "output" },
            releaseSources = { events += "released" },
            replaceHost = { assertEquals("output", it); events += "started" },
            restoreSources = { fail("Unexpected rollback") },
            dispose = { events += "zeroed" },
        )
        assertEquals(listOf("validated", "released", "started", "zeroed"), events)
    }

    @Test fun cancellationDuringReplacementCannotPublishInstalledReceipt() = runBlocking {
        val events=mutableListOf<String>()
        var restored=false
        var disposed=false
        val job=launch {
            ArchiveCompositionStartup(stage={ name,_->events+=name }).start(
                preflight={Unit},releaseSources={},replaceHost={
                    kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                },restoreSources={replaced->assertTrue(replaced);restored=true},dispose={disposed=true})
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(restored)
        assertTrue(disposed)
        assertFalse("HOST_INSTALLED" in events)
        assertTrue("SUPERSEDED" in events)
    }

    @Test fun transactionCannotBeReusedAfterAnyTerminalOutcome() = runBlocking {
        val startup = ArchiveCompositionStartup()
        startup.start(preflight={ Unit },releaseSources={},replaceHost={},restoreSources={fail("unexpected rollback")},dispose={})
        try {
            startup.start<Unit>(preflight={fail("reused transaction reached preflight")},releaseSources={},replaceHost={},restoreSources={},dispose={})
            fail("Expected one-shot rejection")
        } catch (_:IllegalStateException) {}
    }

    @Test fun failedHostReplacementRestoresTheOriginalHostAndZeroesOutput() = runBlocking {
        var restored = false
        var zeroed = false
        try {
            ArchiveCompositionStartup().start(
                preflight = { byteArrayOf(1) }, releaseSources = {},
                replaceHost = { throw IOException("decoder initialization failed") },
                restoreSources = { replaced -> assertTrue(replaced); restored = true },
                dispose = { it.fill(0); zeroed = it.all { b -> b == 0.toByte() } },
            )
            fail("Expected failure")
        } catch (_: IOException) {}
        assertTrue(restored)
        assertTrue(zeroed)
    }

    @Test fun cancelledDecoderReleaseRestoresVideoWithoutReplacingTheHost() = runBlocking {
        var restored = false
        try {
            ArchiveCompositionStartup().start(
                preflight = { Unit }, releaseSources = { throw CancellationException("cancel") },
                replaceHost = { fail("Cancelled handoff") },
                restoreSources = { replaced -> assertFalse(replaced); restored = true }, dispose = {},
            )
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertTrue(restored)
    }
    @Test fun cancelledPreflightResultIsDisposedBeforeDecoderHandoff() = runBlocking {
        var disposed = false
        val startup = ArchiveCompositionStartup()
        val task = launch {
            startup.start(
                preflight = {
                    kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                    byteArrayOf(1)
                },
                releaseSources = { fail("Cancelled preflight must not release source decoders") },
                replaceHost = { fail("Cancelled preflight must not replace host") },
                restoreSources = { fail("Untouched decoders need no rollback") },
                dispose = { it.fill(0); disposed = true },
            )
        }
        task.join()
        assertTrue(disposed)
        assertFalse(startup.sourceDecodersTouched)
        assertFalse(startup.hostReplaced)
    }

    @Test fun rollbackStillRunsWhenFailureDiagnosticsThrowAndCleanupPreservesCancellation() = runBlocking {
        val primary = CancellationException("Superseded during host preparation")
        val diagnostic = IllegalStateException("Diagnostic failure")
        val restore = IllegalStateException("Restore failure")
        val disposal = IllegalStateException("Disposal failure")
        val events = mutableListOf<String>()
        try {
            ArchiveCompositionStartup(stage = { stage, _ ->
                if (stage == "SUPERSEDED") throw diagnostic
            }).start(
                preflight = { Unit },
                releaseSources = { events += "released" },
                replaceHost = { throw primary },
                restoreSources = { assertTrue(it); events += "restored"; throw restore },
                dispose = { events += "disposed"; throw disposal },
            )
            fail("Expected cancellation")
        } catch (error: CancellationException) {
            assertSame(primary, error)
            assertEquals(listOf(diagnostic, restore, disposal), error.suppressed.toList())
        }
        assertEquals(listOf("released", "restored", "disposed"), events)
    }
    @Test fun archiveRetirementAttemptsAllOwnersAndPreservesFirstFailure() {
        val first = IllegalStateException("native release")
        val second = IllegalArgumentException("cache release")
        val called = mutableListOf<Int>()
        val steps = ArchiveRetirementSteps()
        steps.run { called += 1; throw first }
        steps.run { called += 2 }
        steps.run { called += 3; throw second }
        steps.run { called += 4 }
        val failure = runCatching { steps.finish() }.exceptionOrNull()
        assertEquals(listOf(1, 2, 3, 4), called)
        assertTrue(failure === first)
        assertEquals(listOf(second), first.suppressed.toList())
    }

    @Test fun failedCapturePreservesPrimaryCancellationAcrossAllRetirements() {
        val cancelled = CancellationException("Obsolete capture")
        val closeFailure = IOException("Session close")
        val nextFailure = IllegalStateException("Backing release")
        val events = mutableListOf<Int>()
        val steps = ArchiveRetirementSteps(cancelled)
        steps.run { events += 1; throw closeFailure }
        steps.run { events += 2; throw cancelled }
        steps.run { events += 3; throw nextFailure }
        steps.run { events += 4 }
        assertSame(cancelled, runCatching { steps.finish() }.exceptionOrNull())
        assertEquals(listOf(1, 2, 3, 4), events)
        assertEquals(listOf(closeFailure, nextFailure), cancelled.suppressed.toList())
    }

    @Test fun synchronousTrialHandoffFailureKeepsNewRecoveryTicketAfterDisposal() = runBlocking {
        val owner = app.grandvisor.CompositionDiagnosticOwner()
        val original = owner.begin()
        var recovery: Long? = null
        val events = mutableListOf<String>()
        val startup = ArchiveCompositionStartup()
        try {
            startup.start(preflight = { Unit }, releaseSources = { events += "released" },
                replaceHost = { throw IOException("codec rejected") },
                restoreSources = {
                    assertTrue(it)
                    recovery = owner.recoverAfterRollback(original) {
                        events += "rolled back"
                        owner.invalidate()
                    }
                },
                dispose = { events += "disposed" })
            fail("Expected codec rejection")
        } catch (_: IOException) {
            assertFalse(owner.isOwner(original))
            assertTrue(owner.isOwner(requireNotNull(recovery)))
            assertEquals(listOf("released","rolled back","disposed"),events)
            assertTrue(startup.sourceDecodersTouched)
        }
    }
}
