package app.grandvisor

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ReplayPrefixInputStreamTest {
    @Test fun prefixBoundsEveryReadAndSkip() {
        ReplayPrefixInputStream(ByteArrayInputStream("abcdef".toByteArray()),4).use { input ->
            assertEquals(4,input.available())
            assertEquals('a'.code,input.read())
            assertEquals(0L,input.skip(-1))
            assertEquals(2L,input.skip(2))
            assertEquals(1,input.available())
            val bytes=ByteArray(8)
            assertEquals(1,input.read(bytes,2,6))
            assertEquals('d'.code,bytes[2].toInt())
            assertEquals(0,input.available())
            assertEquals(0L,input.skip(Long.MAX_VALUE))
            assertEquals(-1,input.read())
            assertEquals(-1,input.read(bytes))
            assertEquals(0,input.read(bytes,0,0))
        }
    }

    @Test fun skipCannotCrossRegistrationBoundary() {
        ReplayPrefixInputStream(ByteArrayInputStream("abcdef".toByteArray()),3).use { input ->
            assertEquals(3L,input.skip(Long.MAX_VALUE))
            assertEquals(-1,input.read())
        }
    }

    @Test fun prematureEofIsAnExplicitReplayFailure() {
        ReplayPrefixInputStream(ByteArrayInputStream(byteArrayOf(1)),2).use { input ->
            assertEquals(1,input.read())
            assertThrows(EOFException::class.java) { input.read() }
        }
        ReplayPrefixInputStream(ByteArrayInputStream(byteArrayOf(1)),2).use { input ->
            assertEquals(1,input.read(ByteArray(4)))
            assertThrows(EOFException::class.java) { input.read(ByteArray(4)) }
        }
    }

    @Test fun fileSkipCannotHideTruncatedPrefix() {
        val file=java.io.File.createTempFile("pitwall-prefix", ".txt")
        try {
            file.writeBytes(byteArrayOf(1))
            ReplayPrefixInputStream(file.inputStream(),2).use { input ->
                assertThrows(EOFException::class.java) { input.skip(2) }
            }
        } finally { file.delete() }
    }

    @Test fun cannotRewindOrReadWithInvalidBoundsAtEof() {
        ReplayPrefixInputStream(ByteArrayInputStream(byteArrayOf(1)),0).use { input ->
            assertFalse(input.markSupported())
            input.mark(8)
            assertThrows(IOException::class.java) { input.reset() }
            assertThrows(IndexOutOfBoundsException::class.java) { input.read(ByteArray(1),2,0) }
        }
    }
}
