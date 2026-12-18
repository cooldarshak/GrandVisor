package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LayoutBackupReaderTest {
    @Test fun acceptsUtf8WithinBothLimits() {
        assertEquals("a€", readLayoutBackup("a€".byteInputStream(), maxBytes = 4, maxChars = 3))
    }

    @Test fun rejectsExcessBytesAndDecodedCharacters() {
        assertThrows(IllegalArgumentException::class.java) {
            readLayoutBackup("€€".byteInputStream(), maxBytes = 5, maxChars = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readLayoutBackup("abc".byteInputStream(), maxBytes = 10, maxChars = 3)
        }
    }

    @Test fun cancellationCheckStopsReading() {
        assertThrows(IllegalStateException::class.java) {
            readLayoutBackup("abc".byteInputStream()) { throw IllegalStateException("cancelled") }
        }
    }
}
