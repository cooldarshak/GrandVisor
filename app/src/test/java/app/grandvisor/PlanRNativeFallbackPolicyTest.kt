package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanRNativeFallbackPolicyTest {
    @Test fun rollingProgrammeNeedsNoPriorPictureButCannotCompeteWithAnotherCodec() {
        for (count in 0..1) {
            assertTrue(PlanRNativeFallbackPolicy.movingProgramme(true,true,count,count))
            assertFalse(PlanRNativeFallbackPolicy.movingProgramme(false,true,count,count))
            assertFalse(PlanRNativeFallbackPolicy.movingProgramme(true,false,count,count))
        }
        for ((owner,session) in listOf(0 to 1,1 to 2,2 to 2,1 to 0,-1 to -1))
            assertFalse(PlanRNativeFallbackPolicy.movingProgramme(true,true,owner,session))
    }

    @Test fun refusedVideoFallbackLeavesOnlyTheExactProgrammePlayerUntouched() {
        val feed = Any()
        val player = Any()
        for (playing in listOf(true, false)) {
            var playWhenReady = playing
            if (!PlanRNativeFallbackPolicy.preserveProgrammeState(true, feed, feed, player, player))
                playWhenReady = false
            assertEquals(playing, playWhenReady)
        }
        assertFalse(PlanRNativeFallbackPolicy.preserveProgrammeState(false, feed, feed, player, player))
        assertFalse(PlanRNativeFallbackPolicy.preserveProgrammeState(true, feed, Any(), player, player))
        assertFalse(PlanRNativeFallbackPolicy.preserveProgrammeState(true, feed, feed, player, Any()))
        assertFalse(PlanRNativeFallbackPolicy.preserveProgrammeState(true, feed, feed, null, null))
    }

    private fun c(id:Int,active:Int,audible:Boolean=false)=PlanRNativeFallbackPolicy.Candidate(id,active,audible)
    @Test fun activeOwnerWinsOverAudiblePreference(){
        assertEquals(2,PlanRNativeFallbackPolicy.choose(listOf(c(1,0,true),c(2,1)),1))
    }
    @Test fun noSecondDecoderWhenOwnershipUncertain(){
        assertNull(PlanRNativeFallbackPolicy.choose(listOf(c(1,1),c(2,1)),1))
        assertNull(PlanRNativeFallbackPolicy.choose(listOf(c(1,-1)),1))
    }
    @Test fun preferredOrAudibleWhenAllRetired(){
        val rows=listOf(c(1,0),c(2,0,true))
        assertEquals(1,PlanRNativeFallbackPolicy.choose(rows,1))
        assertEquals(2,PlanRNativeFallbackPolicy.choose(rows,null))
        assertNull(PlanRNativeFallbackPolicy.choose(emptyList(),null))
    }
}
