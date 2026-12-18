package app.grandvisor

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class LiveRecordingTailTest {
    @Test fun completePrefixSurvivesPartialUtf8Record() {
        val file=File.createTempFile("pitwall-tail", ".txt")
        try {
            val prefix="#session\tfixture\nTimingData\t1\t0\t{}\n".toByteArray()
            val partial="Position.z\t2\t0\t".toByteArray()+byteArrayOf(0xe2.toByte(),0x82.toByte())
            file.writeBytes(prefix+partial)
            assertEquals(partial.size.toLong(),repairLiveRecordingTail(file))
            assertArrayEquals(prefix,file.readBytes())
            assertEquals(0L,repairLiveRecordingTail(file))
        } finally { file.delete() }
    }

    @Test fun scanAcrossBlocksAndBoundedFailurePreservesBytes() {
        val file=File.createTempFile("pitwall-tail-large", ".txt")
        try {
            val prefix="header\nvalid\n".toByteArray()
            val bytes=prefix+ByteArray(20_000){65}
            file.writeBytes(bytes)
            assertThrows(IOException::class.java) { repairLiveRecordingTail(file,8_192) }
            assertArrayEquals(bytes,file.readBytes())
            assertEquals(20_000L,repairLiveRecordingTail(file))
            assertArrayEquals(prefix,file.readBytes())
        } finally { file.delete() }
    }

    @Test fun partialHeaderHasNoPublishablePrefix() {
        val file=File.createTempFile("pitwall-tail-header", ".txt")
        try {
            file.writeText("#session\t")
            assertEquals(9L,repairLiveRecordingTail(file))
            assertEquals(0L,file.length())
        } finally { file.delete() }
    }
}
