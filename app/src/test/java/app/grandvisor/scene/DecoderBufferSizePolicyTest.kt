package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class DecoderBufferSizePolicyTest {
    @Test fun sameOwnerSameDimensionsDoesNotRepeatDriverRequest() {
        assertTrue(DecoderBufferSizePolicy.needsRequest(0,0,1920,1088))
        assertFalse(DecoderBufferSizePolicy.needsRequest(1920,1088,1920,1088))
        assertTrue(DecoderBufferSizePolicy.needsRequest(1920,1088,1920,2176))
        assertTrue(DecoderBufferSizePolicy.needsRequest(1920,1088,3840,1088))
        assertTrue(DecoderBufferSizePolicy.needsRequest(0,0,1920,1088)) // replacement texture
        assertTrue(DecoderBufferSizePolicy.needsRequest(1920,1088,3840,1088)) // failed prior request not committed
    }
}
