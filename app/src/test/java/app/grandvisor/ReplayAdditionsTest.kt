package app.grandvisor

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ReplayAdditionsTest {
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
