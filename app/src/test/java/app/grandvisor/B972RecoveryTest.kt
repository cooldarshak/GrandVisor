package app.grandvisor

import app.grandvisor.cast.local.shouldRecoverBakedLiveWindow
import androidx.media3.common.PlaybackException
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader

class B972RecoveryTest {
    @Test fun liveWindowRecoveryIsSpecificAndBounded() {
        val code = PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        assertTrue(shouldRecoverBakedLiveWindow(code, true, false))
        assertFalse(shouldRecoverBakedLiveWindow(code, false, false))
        assertFalse(shouldRecoverBakedLiveWindow(code, true, true))
        assertFalse(shouldRecoverBakedLiveWindow(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, true, false))
    }
    @Test fun anrTraceIsBoundedEvenForHugeSingleLine() {
        assertEquals("abc", readBoundedAnrTrace(StringReader("abcdef"), 3))
        assertEquals(24 * 1024, readBoundedAnrTrace(StringReader("x".repeat(1024 * 1024))).length)
        assertEquals("", readBoundedAnrTrace(StringReader("")))
        val redacted = DiagnosticRedaction.redact(readBoundedAnrTrace(StringReader("https://secret.example/token\nAuthorization: Bearer private")))
        assertFalse(redacted.contains("secret.example"))
        assertFalse(redacted.contains("private"))
    }
}
