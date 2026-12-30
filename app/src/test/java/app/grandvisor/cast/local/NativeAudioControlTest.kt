package app.grandvisor.cast.local

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeAudioControlTest {
    @Test fun receiverWaitsForBothPictureAndRequestedProgramme() {
        assertFalse(NativeAudioControl.canConfirmPicture(false, true, 2, null))
        assertFalse(NativeAudioControl.canConfirmPicture(true, true, null, 2))
        assertFalse(NativeAudioControl.canConfirmPicture(true, true, 2, 3))
        assertTrue(NativeAudioControl.canConfirmPicture(true, true, 2, null))
        assertTrue(NativeAudioControl.canConfirmPicture(true, false, null, null))
    }

    @Test fun selectionUsesOnlyCurrentLoadAndBoundedRepresentation() {
        val command = NativeAudioControl.command("active-load", 3)
        assertEquals(3, NativeAudioControl.decode(command, "active-load"))
        assertNull(NativeAudioControl.decode(command, "old-load"))
        assertEquals(7, NativeAudioControl.decode(command.put("index", 7), "active-load"))
        assertNull(NativeAudioControl.decode(command.put("index", 8), "active-load"))
        for (value in listOf("3", 3.5, true, JSONObject.NULL, 4294967299L))
            assertNull(NativeAudioControl.decode(command.put("index", value), "active-load"))
        assertNull(NativeAudioControl.decode(command.put("index", 1).put("playbackId", 123), "123"))
        assertEquals("pitwall-audio-0", NativeAudioControl.representationId(0))
        assertThrows(IllegalArgumentException::class.java) { NativeAudioControl.command("active", -1) }
        assertEquals(3, NativeAudioControl.initialIndex(command.put("pitwallAudio", 3)))
        assertThrows(IllegalArgumentException::class.java) {
            NativeAudioControl.initialIndex(command.put("pitwallAudio", "3"))
        }
    }
}
