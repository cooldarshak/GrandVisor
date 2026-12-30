package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ProtectedRepresentationTest {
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
