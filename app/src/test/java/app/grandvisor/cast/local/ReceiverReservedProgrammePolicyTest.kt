package app.grandvisor.cast.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverReservedProgrammePolicyTest {
    @Test fun ordinaryFreshReservationDoesNotRequireAnA12Marker() {
        assertTrue(ReceiverReservedProgrammePolicy.markerAllowed(reservedProgramme = true, a12Startup = false))
        assertTrue(ReceiverReservedProgrammePolicy.markerAllowed(reservedProgramme = true, a12Startup = true))
    }

    @Test fun a12MarkerCannotTurnAnOrdinaryPlayIntoAReservedProgramme() {
        assertTrue(ReceiverReservedProgrammePolicy.markerAllowed(reservedProgramme = false, a12Startup = false))
        assertFalse(ReceiverReservedProgrammePolicy.markerAllowed(reservedProgramme = false, a12Startup = true))
    }
}
