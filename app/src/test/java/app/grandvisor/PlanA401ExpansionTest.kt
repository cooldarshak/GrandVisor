package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA401ExpansionTest {
    private val original=listOf(1033,1009,1016,1011,1005,1020).map { it to Any() }
    private fun pending()=ArchiveExpansion(original,original.take(4).map { it.first }.toSet(),1033)

    @Test fun rapidSixToThreeKeepsBothRequestedOnboardsAndExactOwners() {
        val attempt=pending()
        var selected=original
        for (closed in listOf(1016,1011,1009)) {
            assertTrue(attempt.hide(selected,listOf(closed)))
            selected=selected.filterNot { it.first==closed }
            assertTrue(attempt.matches(selected))
            assertTrue(attempt.isHidden(closed))
            assertFalse(attempt.hide(selected,listOf(closed)))
        }
        assertEquals(listOf(1033,1005,1020),original.map { it.first }.filterNot(attempt::isHidden))
        assertFalse(attempt.matches(selected.reversed()))
        assertFalse(attempt.matches(selected.dropLast(1)+(1020 to Any())))
        assertFalse(attempt.matches(original))
    }
    @Test fun expansionRejectsNewSourcesAudioTransferAndForeignTokensAtomically() {
        val attempt=pending()
        for (bad in listOf(listOf(1033),listOf(1009,1005),listOf(1009,1009),listOf(999),emptyList())) {
            assertFalse(attempt.hide(original,bad))
            assertFalse(attempt.changed)
        }
        assertFalse(attempt.hide(original.dropLast(1)+(1020 to Any()),listOf(1009)))
        assertFalse(ArchiveExpansion(original,setOf(1009,1033,1111),1033).hide(original,listOf(1009)))
        assertFalse(ArchiveExpansion(original,original.map{it.first}.toSet(),1033).hide(original,listOf(1009)))
        assertTrue(attempt.hide(original,listOf(1009,1016,1011)))
        assertTrue(attempt.matches(listOf(original[0])+original.takeLast(2)))
    }
    @Test fun immediateUndoIsProtectedButCannotRenewOrWaitForRefill() {
        fun grace(age:Long, visible:Int=1, reserve:Long=11_510L, recovering:Boolean=false,
                  speed:Float=1f, pressure:Boolean=false)=
            RetainedArchiveProjection.dispatchGraceMs(age,visible,reserve,recovering,speed,pressure)
        assertEquals(120L,grace(30))
        assertEquals(73L,grace(77))
        assertEquals(0L,grace(150))
        assertEquals(0L,grace(5358))
        assertEquals(0L,grace(0,visible=3))
        assertEquals(0L,grace(0,reserve=1493))
        assertEquals(0L,grace(0,recovering=true))
        assertEquals(0L,grace(0,speed=2f))
        assertEquals(0L,grace(0,pressure=true))
    }

    @Test fun startupRetirementCanHideLastSilentCameraWhileTheSameSpliceIsArmed() {
        val pair = original.take(2)
        val retirement = ArchiveExpansion(pair, pair.map { it.first }.toSet(), 1033, retiring = true)
        val owner = Any()
        var staged = emptySet<Int>()
        retirement.staged(owner) { ids -> staged = ids; true }
        assertFalse(retirement.hide(pair, listOf(1009), Any()))
        assertFalse(retirement.hide(pair, listOf(1033), owner))
        assertTrue(retirement.hide(pair, listOf(1009), owner))
        assertEquals(setOf(1009), staged)
        assertTrue(retirement.matches(pair.take(1)))
        assertFalse(retirement.matches(pair))
    }

    @Test fun wideDirectorEditCanHideAnIncumbentButNeverTheProgrammeOrAnIncomingTile() {
        for (total in 9..10) {
            val ordered = (1..total).map { it to Any() }
            val pending = ArchiveExpansion(ordered,(1..6).toSet(),1)
            assertFalse(pending.hide(ordered,listOf(1)))
            assertFalse(pending.hide(ordered,listOf(total)))
            assertTrue(pending.hide(ordered,listOf(2,4)))
            assertTrue(pending.matches(ordered.filterNot { it.first == 2 || it.first == 4 }))
        }
    }
}
