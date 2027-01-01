package app.grandvisor

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ReplayAdditionsTest {
    @Test fun transientQualityFailureRefundsOnceAndPermanentFailureNeverRefunds() {
        val attempts = mutableMapOf("camera" to 1, "other" to 1)
        val retried = mutableSetOf<String>()
        val timeout = java.net.SocketTimeoutException()
        assertFalse(CameraDemand.retryTransientUpgrade(attempts, retried, "camera",
            app.grandvisor.tiled.ArchiveVodMediaException("Invalid atlas", false, timeout)))
        assertFalse(CameraDemand.retryTransientUpgrade(attempts, retried, "camera",
            app.grandvisor.tiled.PermanentCaptureException("Incompatible source")))
        assertTrue(CameraDemand.retryTransientUpgrade(attempts, retried, "camera", timeout))
        assertNull(attempts["camera"])
        assertEquals(1, attempts["other"])
        attempts["camera"] = 1
        assertFalse(CameraDemand.retryTransientUpgrade(attempts, retried, "camera", timeout))
        assertEquals(1, attempts["camera"])
    }

    @Test fun bakedRecoveryFindsMeasuredLowSourcesAndRespectsDirectorCaps() {
        val actual = mapOf("programme" to (640 to 360), "manual" to (480 to 270),
            "automatic" to (640 to 360), "director" to (480 to 270), "ready" to (960 to 540))
        val eligible = setOf("automatic", "director", "ready", "missing")
        assertEquals(mapOf("automatic" to 360),
            CameraDemand.recoverableBakedPreviews(eligible,actual,mapOf("director" to 270)) { 1080 })
        assertEquals(mapOf("director" to 270),
            CameraDemand.recoverableBakedPreviews(eligible,actual,mapOf("director" to 360)) { 360 })
    }

    @Test fun retainedDirectorPromotionUsesVerifiedHeightAndRespectsPins() {
        assertTrue(CameraDemand.recoverablePromotion(360,360,540,false))
        assertTrue(CameraDemand.recoverablePromotion(270,270,360,false))
        assertFalse(CameraDemand.recoverablePromotion(360,null,540,false))
        assertFalse(CameraDemand.recoverablePromotion(360,270,540,false))
        assertFalse(CameraDemand.recoverablePromotion(360,360,540,true))
        assertFalse(CameraDemand.recoverablePromotion(360,360,360,false))
        assertFalse(CameraDemand.recoverablePromotion(540,540,1080,false))
    }

    @Test fun build178BudgetsTimingAndTrackerAsWellAsDriversBeforeFetchingSixSevenAndEight() {
        // IDs are from the replay. Neither 1003 nor 1004 has a driver number.
        val five = linkedMapOf("1033" to 1080, "1006" to 540, "1040" to 540, "1024" to 540, "1003" to 1080)
        val six = five + ("1004" to 1080)
        val seven = six + ("1014" to 540)
        val eight = seven + ("1021" to 540)
        fun plan(installed: Map<String,Int>, requested: Map<String,Int>, pins: Set<String> = emptySet()) =
            ReplayAdditions.compactCeilings(installed,requested,1080,"1033",requested.keys - "1033",pins)
        val first = plan(five,six)
        assertEquals(mapOf("1004" to 540),first)
        val activeSix = six + first
        assertTrue(plan(activeSix,seven).isEmpty())
        val activeSeven = seven + activeSix
        assertTrue(plan(activeSeven,eight).isEmpty())
        assertEquals(14L,ReplayAdditions.estimatedUnits(eight + activeSeven))

        // A superseded 7th choice leaves the original six installed. Both
        // incoming drivers and one inherited high source must now fit.
        assertEquals(17L,ReplayAdditions.estimatedUnits(eight))
        assertEquals(first,plan(six,eight))
        assertEquals(mapOf("1003" to 540),plan(six,eight,setOf("1004")))
        assertTrue(plan(six,eight,setOf("1003","1004")).isEmpty())
        assertEquals(first,plan(six,eight.mapValues { if (it.key in six) 0 else it.value }))
        assertEquals(1080,(eight + plan(six,eight)).getValue("1033"))
        assertTrue(plan(six,eight - "1033").isEmpty())
    }

    @Test fun build178CloseAfter540UpgradeKeepsInstalledGeometryWithoutBypassingAPin() {
        val old = mapOf("driver" to 270)
        val actual = mapOf("main" to 1080, "driver" to 540, "tracker" to 540, "other" to 540)
        val current = CameraDemand.visiblePreviews(old,setOf("driver","tracker"),actual,emptySet()) { 1080 }
        assertEquals(mapOf("driver" to 540, "tracker" to 540), current)
        assertNull(CameraDemand.upgradeHeight(540,listOf(1920 to 1080),1080,2,0))
        assertEquals(540,CameraDemand.upgradeHeight(270,listOf(1920 to 1080,960 to 540),1080,2,0))
        val retained = CameraDemand.visiblePreviews(current,emptySet(),actual - "other",emptySet()) { 1080 }
        assertEquals(current,retained)
        val binding = InstalledClearTileBinding(actual.keys.toList(),actual.keys.mapIndexed { i,key -> i to key })
        fun accepts(heights: Map<String,Int>): Boolean {
            val visible = (actual - "other").entries.mapIndexed { i,(key,h) ->
                RetainedArchiveProjection.Feed(i,key,
                    RetainedArchiveProjection.projectedHeight(1080,h,null,heights[key]),h)
            }
            return RetainedArchiveProjection.admitted(binding,4,visible,540,540)
        }
        assertTrue(accepts(retained))
        assertFalse(accepts(CameraDemand.visiblePreviews(current,emptySet(),actual,setOf("driver")) { 1080 }))
    }

    @Test fun choiceIntervalAndUnchangedDeclinesKeepAllEightAttemptsHonest() {
        assertEquals(1000.0, ReplayAdditions.elapsedFromChoice(996.0,4.0))
        assertEquals(700.0, ReplayAdditions.elapsedFromChoice(696.75,3.25))
        for (missing in listOf(null,-1.0,Double.NaN,Double.POSITIVE_INFINITY)) {
            assertNull(ReplayAdditions.elapsedFromChoice(3.0,missing))
            assertNull(ReplayAdditions.elapsedFromChoice(missing,3.0))
        }
        for (mask in 0..31) assertEquals(mask == 31, ReplayAdditions.canContinueAfterDecline(
            if (mask and 1 == 1) "ARCHIVE_FAILED_PREFLIGHT" else "ARCHIVE_FAILED_CUT",
            mask and 2 != 0, mask and 4 != 0, mask and 8 != 0, mask and 16 != 0))
    }

    @Test fun coldRosterRechecksEachChoiceAndDoesNotRecycleWarmOrConsumedDrivers() {
        val deck = ArrayDeque(listOf("23","55","77","10","31"))
        val warm = mutableSetOf("23")
        assertEquals("55",ReplayAdditions.drawCold(deck) { it !in warm })
        warm += "77"
        assertEquals("10",ReplayAdditions.drawCold(deck) { it !in warm })
        assertNull(ReplayAdditions.drawCold(deck) { false })
        assertNull(ReplayAdditions.drawCold(deck) { true })
    }

    @Test fun replacingDirectorAndHiddenSlotsStillRequiresTheUnchangedProgrammeAndRetainedMembers() {
        val old = setOf("main","pinned","prior","masked")
        val next = setOf("main","pinned","new")
        fun retire(visible: Set<String>, authorized: Set<String>) =
            ReplayAdditions.retiringCameras(old,visible,setOf("masked"),authorized,"main",setOf("pinned"))
        val expired = retire(next,setOf("prior"))
        assertEquals(setOf("prior","masked"),expired)
        assertTrue(ReplayAdditions.canReconstruct(old-expired,next,setOf("new"),true))
        assertTrue(retire(next,emptySet()).isEmpty())
        assertTrue(retire(next-"main",old).isEmpty())
        assertTrue(retire(next-"pinned",old).isEmpty())
        assertTrue(retire(old-"prior",old).isEmpty())
    }

    @Test fun wideAutoPreviewRequestsAnActualIncreaseOrSkipsTheHandoff() {
        val ladder = listOf(480 to 270,640 to 360,960 to 540,1920 to 1080)
        assertEquals(540,CameraDemand.upgradeHeight(270,ladder,Int.MAX_VALUE,9,0))
        assertEquals(360,CameraDemand.upgradeHeight(270,ladder,Int.MAX_VALUE,9,1))
        assertEquals(360,CameraDemand.upgradeHeight(270,ladder,360,9,0))
        assertNull(CameraDemand.upgradeHeight(270,ladder,270,9,0))
        assertNull(CameraDemand.upgradeHeight(270,ladder.take(1),1080,9,0))
        assertNull(CameraDemand.upgradeHeight(360,ladder,360,9,0))
        assertNull(CameraDemand.upgradeHeight(270,ladder,1080,9,2))
        assertEquals(540,CameraDemand.upgradeHeight(360,ladder,1080,9,0))
        assertNull(CameraDemand.upgradeHeight(360,ladder,1080,9,1))
        assertNull(CameraDemand.upgradeHeight(270,listOf(960 to 540, 960 to 540),1080,9,1))
    }

    @Test fun eightPicksExerciseEachPartOfTheIntervalTwice() {
        for (seed in 0..99) {
            val phases = ReplayAdditions.phases(8,Random(seed))
            assertEquals(8,phases.size)
            phases.chunked(4).forEach { assertEquals((0..3).toList(),it.sorted()) }
            for (i in 0..7) assertEquals(i,ReplayAdditions.phases(i,Random(seed)).size)
        }
    }
    @Test fun activeMetadataAloneCannotSuppressSmallInitialOffer() {
        for (body in listOf(false,true)) for (window in listOf(false,true)) for (count in 1..2)
            assertEquals(body && window && count==1,ReplayAdditions.reusePreparedBody(body,window,count))
    }
    @Test fun admitOnlyPureOnboardAdditionsAndBoundPairs() {
        val programme=setOf("F1")
        val pair=setOf("5","51")
        assertTrue(ReplayAdditions.canReconstruct(programme,programme+pair,pair,true))
        assertFalse(ReplayAdditions.canReconstruct(programme,programme+pair,pair,false))
        assertFalse(ReplayAdditions.canReconstruct(programme,pair,pair,true))
        assertFalse(ReplayAdditions.canReconstruct(programme,programme+"TV",pair,true))
        assertFalse(ReplayAdditions.canReconstruct(programme,programme,pair,true))
        val eight = (60..67).map(Int::toString).toSet()
        assertTrue(ReplayAdditions.canReconstruct(eight,eight+pair,pair,true))
        assertFalse(ReplayAdditions.canReconstruct(eight,eight+pair,pair,false))
        assertFalse(ReplayAdditions.canReconstruct(eight+"22",eight+"22"+pair,pair,true))
        assertTrue(ReplayAdditions.canReconstruct(eight,eight+"51",pair,false))
    }
    @Test fun replay171KeepsProgrammeAndPinnedSizesAndMakesRoomForEight() {
        val current=linkedMapOf("F1" to 1080,"18" to 270,"41" to 1080,"87" to 1080)
        val five=current+("77" to 1080)
        val eight=five+mapOf("A" to 540,"B" to 540,"C" to 540)
        val pins=setOf("A","B","C")
        val drivers=eight.keys-"F1"
        assertEquals(17L, ReplayAdditions.estimatedUnits(five))
        assertTrue(ReplayAdditions.compactIncumbents(current,five,"F1",drivers,pins).isEmpty())
        assertEquals(setOf("87"),ReplayAdditions.compactIncumbents(current,eight,"F1",drivers,pins))
        assertEquals(setOf("41"),ReplayAdditions.compactIncumbents(current,eight,"F1",drivers,pins+"87"))
        assertTrue(ReplayAdditions.compactIncumbents(current,eight,"F1",drivers,pins+"87"+"41").isEmpty())
    }
}
