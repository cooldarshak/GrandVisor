package app.grandvisor

import java.io.StringReader
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class BoundedTimingTextTest {
    @Test fun exactLimitAcceptedAndOverflowRejected() {
        assertEquals("abc", readTimingTextBounded(StringReader("abc"), 3))
        assertThrows(IOException::class.java) { readTimingTextBounded(StringReader("abcd"),3) }
        assertEquals("",readTimingTextBounded(StringReader(""),0))
        assertThrows(IOException::class.java) { readTimingTextBounded(StringReader("a"),0) }
    }
    @Test fun cancellationCheckedBetweenReads() {
        var checks = 0
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            readTimingTextBounded(StringReader("a".repeat(16384)),32768) {
                if (++checks == 2) throw kotlinx.coroutines.CancellationException()
            }
        }
        assertEquals(2,checks)
    }
}
