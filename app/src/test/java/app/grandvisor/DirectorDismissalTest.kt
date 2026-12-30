package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DirectorDismissalTest {
    @Test fun pendingUndoOnlyDismissesMatchingRetiredEventsOnceOnTheSameClock() {
        val original = DirectorShot(DirectorView.PREDICTOR,listOf("4"),1_000L)
        val other = original.copy(drivers=listOf("16"))
        val cooldown = DirectorEventCooldown()
        cooldown.advance(3L,2_000L)
        val undo = DirectorDismissal(3L,mapOf(10 to (original to "4"),11 to (other to "16")))
        assertFalse(cooldown.blocks(original,"4"))
        undo.commit(4L,listOf(10),2_000L,cooldown)
        undo.commit(3L,listOf(12),2_000L,cooldown)
        assertFalse(cooldown.blocks(original,"4"))
        undo.commit(3L,listOf(10),2_500L,cooldown)
        assertTrue(cooldown.blocks(original,"4"))
        assertFalse(cooldown.blocks(original.copy(utc=1_100L),"4"))
        assertFalse(cooldown.blocks(other,"16"))
        undo.commit(3L,listOf(10),3_000L,cooldown)
        cooldown.advance(3L,2_500L+SmartDirector.COOLDOWN_MS)
        assertFalse(cooldown.blocks(original,"4"))
    }
}
