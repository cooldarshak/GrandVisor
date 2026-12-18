package app.grandvisor
import org.junit.Assert.*
import org.junit.Test
class PlanJFirstDrawWatchdogTest{
    @Test fun independentRoleAndDataReadiness(){
        val w=PlanJFirstDrawWatchdog(15000)
        assertNull(w.check(setOf("tower"),setOf("tower"),0))
        assertNull(w.check(setOf("map"),emptySet(),14000))
        assertNull(w.check(setOf("map"),setOf("map"),20000))
        assertNull(w.check(setOf("map"),setOf("map"),34999))
        assertEquals("map",w.check(setOf("map"),setOf("map"),35000))
    }
    @Test fun surfaceReplacementAndCoverageLossResetOnlyAffectedRole(){
        val w=PlanJFirstDrawWatchdog(15000)
        w.check(setOf("map","tower"),setOf("map","tower"),0)
        w.reset("map")
        assertNull(w.check(setOf("map","tower"),setOf("map","tower"),14000))
        assertEquals("tower",w.check(setOf("map","tower"),setOf("map","tower"),15000))
        assertNull(w.check(setOf("map"),emptySet(),16000))
        assertNull(w.check(setOf("map"),setOf("map"),30000))
    }
    @Test fun unqualifiedSurfaceReplacementGetsFullWindow(){
        val w=PlanJFirstDrawWatchdog(15000)
        assertNull(w.check(setOf("map"),setOf("map"),0))
        w.reset("map")
        assertNull(w.check(setOf("map"),setOf("map"),14999))
        assertNull(w.check(setOf("map"),setOf("map"),29998))
        assertEquals("map",w.check(setOf("map"),setOf("map"),29999))
    }
    @Test fun hostedDrawProofNeverSurvivesSurfaceGeneration(){
        val proof=PlanJHostedDrawProof(setOf("map","tower"))
        proof.drawn("map");proof.drawn("tower")
        assertTrue(proof.ready)
        proof.reset()
        assertFalse(proof.ready)
        proof.drawn("tower")
        assertFalse(proof.ready)
        proof.drawn("map")
        assertTrue(proof.ready)
    }
    @Test fun nativeRemotePressOnlyDispatchesOneTapOrHold(){
        val press=DriverRemotePress()
        assertFalse(press.down(false))
        assertFalse(press.down(false))
        assertTrue(press.up(false))
        assertFalse(press.up(false))
        assertFalse(press.down(false))
        assertTrue(press.down(true))
        assertFalse(press.down(true))
        assertFalse(press.up(false))
        assertFalse(press.down(false))
        assertFalse(press.up(true))
        assertFalse(press.down(false))
        press.reset()
        assertFalse(press.up(false))
    }

    @Test fun towerRemoteSelectionRejectsReorderedRankSlotAndCancelledPress(){
        val input=TowerRemoteSelection()
        input.down("81");input.down("81")
        assertTrue(input.up("81",false))
        assertFalse(input.up("81",false))
        input.down("81");input.down("1")
        assertFalse(input.up("1",false))
        input.down("6");assertFalse(input.up("6",true))
        input.down("6");input.reset();assertFalse(input.up("6",false))
        input.down("1");assertTrue(input.up("1",false))
    }
}
