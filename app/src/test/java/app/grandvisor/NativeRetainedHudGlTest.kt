package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeRetainedHudGlTest {
    @Test fun acceptedPoseAndBitmapForbidReferencePackingAndConversion() {
        repeat(1200) { n ->
            assertEquals(n % 4, HudFramePath.draw(n % 4) { error("duplicate descriptor") })
            assertEquals(true, HudFramePath.upload(true) { error("duplicate conversion") })
        }
        var packets = 0
        var pixels = 0
        assertEquals(2, HudFramePath.draw(-1) { packets++; 2 })
        assertEquals(false, HudFramePath.upload(false) { pixels++; false })
        assertEquals(1, packets)
        assertEquals(1, pixels)
    }

    @Test fun rgbaUploadsPreservePremultipliedBlendContract(){
        assertEquals(0x80402010.toInt(),NativeRetainedHudGl.premultiplyArgb(0x80804020.toInt()))
        assertEquals(0x00000000,NativeRetainedHudGl.premultiplyArgb(0x00ff8040))
        assertEquals(0xff12abef.toInt(),NativeRetainedHudGl.premultiplyArgb(0xff12abef.toInt()))
    }
}
