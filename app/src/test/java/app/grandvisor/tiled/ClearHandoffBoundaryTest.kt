package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ClearHandoffBoundaryTest {
    @Test fun freezeIsNotDecoderRetirement(){
        val boundary=ClearHandoffBoundary()
        assertFalse(boundary.clockFrozen)
        assertFalse(boundary.decoderReleaseStarted)
        boundary.freezeClock()
        assertTrue(boundary.clockFrozen)
        assertFalse(boundary.decoderReleaseStarted)
        boundary.beginDecoderRelease()
        assertTrue(boundary.decoderReleaseStarted)
    }
    @Test fun remoteHandoffCanRetireWithoutLocalFreeze(){
        val boundary=ClearHandoffBoundary()
        boundary.beginDecoderRelease()
        assertFalse(boundary.clockFrozen)
        assertTrue(boundary.decoderReleaseStarted)
    }
}
