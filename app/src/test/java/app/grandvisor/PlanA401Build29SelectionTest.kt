package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA401Build29SelectionTest {
    private val removedAt = 90_000L
    private val owner = Any()
    private var authorized = true
    private val reservation = RetainedArchiveProjection.PickerReservation(owner) { authorized }

    private fun remaining(offset: Long, current: Any = owner, reserve: Long = 6_000L,
                          speed: Float = 1f, pressure: Boolean = false) =
        reservation.remainingMs(current, removedAt + offset, removedAt, removedAt + 250L,
            reserve, speed, pressure)

    @Test fun build29ReselectionSurvivesRetirementClaimUntilApply() {
        // Trace 17. A committed camera selection was still waiting for Apply
        // when preparation started at 669 ms and claimed the graph at 884 ms.
        assertTrue(RetainedArchiveProjection.holdForPicker(removedAt + 167, removedAt,
            removedAt + 250, 6_000, false))
        for (elapsed in listOf(167L, 669L, 884L, 1_177L)) {
            assertEquals(1_750L - elapsed, remaining(elapsed))
        }
        assertEquals(0L, remaining(1_750))
        val reopened = RetainedArchiveProjection.PickerReservation(owner) { true }
        assertEquals(0L, reopened.remainingMs(owner, removedAt + 1_751, removedAt,
            removedAt + 250, 10_000, 1f, false))
    }

    @Test fun pickerHoldExpiresWithSelectionAuthorityOrPlaybackHeadroom() {
        assertEquals(0L, remaining(669, current = Any()))
        assertEquals(0L, remaining(-1))
        assertEquals(0L, remaining(669, pressure = true))
        assertEquals(0L, remaining(669, reserve = 5_999))
        assertEquals(0L, remaining(669, speed = 1.5f))
        authorized = false
        assertEquals(0L, remaining(669))
        assertFalse(RetainedArchiveProjection.holdForPicker(removedAt + 669, removedAt,
            removedAt + 250, 6_000, false))
    }

    private val six = listOf(1033, 1009, 1016, 1011, 1005, 1020).map { it to Any() }
    private val mask = ArchiveExpansion(six, six.take(4).map { it.first }.toSet(), 1033)

    @Test fun build29PostClaimCloseKeepsThePublisherAndBothNewOnboards() {
        val applied = mutableListOf<Set<Int>>()
        val capture = Any()
        mask.staged(capture) { applied.add(it) }
        // The first close reached the owner 136 ms after claim. No time-based
        // exemption is allowed. Every close must reach that exact renderer.
        var visible = six
        for (id in listOf(1016, 1011, 1009)) {
            assertTrue(mask.hide(visible, listOf(id), capture))
            visible = visible.filterNot { it.first == id }
            assertTrue(mask.matches(visible))
            assertEquals(mask.hiddenIds(), applied.last())
        }
        assertEquals(3, applied.size)
        assertEquals(listOf(1033, 1005, 1020), visible.map { it.first })
        assertFalse(mask.hide(visible, listOf(1033), capture))
        assertFalse(mask.hide(visible, listOf(1005), capture))
        assertEquals(3, applied.size)
    }

    @Test fun staleCaptureOrRejectedRenderCannotCommitAClose() {
        val old = Any()
        val current = Any()
        assertTrue(mask.hide(six, listOf(1016)))
        val visible = six.filterNot { it.first == 1016 }
        var calls = 0
        mask.staged(old) { fail("Detached publisher"); false }
        mask.endStage(old)
        mask.staged(current) { ids ->
            ++calls
            assertEquals(setOf(1016, 1011), ids)
            false
        }
        mask.endStage(old)
        assertFalse(mask.hide(visible, listOf(1011), old))
        assertFalse(mask.hide(visible, listOf(1011)))
        assertEquals(0, calls)
        assertFalse(mask.hide(visible, listOf(1011), current))
        assertEquals(1, calls)
        assertTrue(mask.matches(visible))
        assertEquals(setOf(1016), mask.hiddenIds())
        mask.endStage(current)
        assertFalse(mask.hide(visible, listOf(1011), current))
    }
}
