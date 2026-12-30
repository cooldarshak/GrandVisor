package app.grandvisor.tiled

import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ProtectedRepresentationTest {
    @Test fun rationalTimingRequiresACompletePairAndAgreesAcrossSources(){
        fun rate(n:Long?,d:Long?,vn:Long?=null,vd:Long?=null,avg:Int=0)=
            ProtectedHevcLiveComposition.protectedFrameRate(n,d,vn,vd,avg)
        assertEquals(25 to 1,rate(50,2))
        assertEquals(50 to 1,rate(100,null,50,1))
        assertEquals(30_000 to 1001,rate(30_000,1001))
        assertEquals(60_000 to 1001,rate(null,null,60_000,1001))
        assertEquals(25 to 1,rate(100,null,null,1,6400))
        assertThrows(IllegalArgumentException::class.java){ rate(50,null,null,1) }
        assertThrows(IllegalArgumentException::class.java){ rate(0,1) }
        assertThrows(IllegalArgumentException::class.java){ rate(25,1,50,1) }
        assertThrows(IllegalArgumentException::class.java){ rate(241,1) }
        assertThrows(ArithmeticException::class.java){ rate(Long.MAX_VALUE,1) }
    }

    @Test fun redactedRotationChangesEveryLaneButIdenticalReparseDoesNot() {
        fun signature(kid: Byte, iv: Byte) = ProtectedHevcLiveComposition.RepresentationSignature(
            7L, 960, 540, 90_000L, "hev1", 4, listOf("same"),
            CmafBoxInspector.TrackEncryptionMetadata(1, true, 0, 1, 9, 16,
                ProtectedValueFingerprint.fromBytes("kid", ByteArray(16) { kid }),
                ProtectedValueFingerprint.fromBytes("iv", ByteArray(16) { iv })))
        val initial = signature(1, 2)
        assertEquals(initial, signature(1, 2))
        for (changed in listOf(signature(3, 2), signature(1, 4))) {
            assertEquals(initial.toString(), changed.toString())
            assertNotEquals(listOf(initial, initial), listOf(changed, changed))
        }
    }
}
