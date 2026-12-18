package app.grandvisor

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class PlanA25LoopbackOriginTest {
    @Test fun startupAndMotionAreIndependentOfMidpoint() {
        val fixture = File.createTempFile("phase-origin", ".mp4")
        val payload = ByteArray(131072)
        fixture.writeBytes(payload)
        try {
            for (mode in listOf(PlanA25LoopbackOrigin.FaultMode.BEFORE_OUTPUT, PlanA25LoopbackOrigin.FaultMode.DURING_OUTPUT)) {
                PlanA25LoopbackOrigin(fixture, faultMode=mode).use { origin ->
                    val window=DecoderQueueWindow()
                    window.sample(true,180_000)
                    window.sample(true,120_000)
                    window.sample(false,20_000)
                    origin.codecProgress = java.util.function.LongSupplier { window.progressUs() }
                    origin.queueReader=java.util.function.Supplier { window.snapshot() }
                    fun readRange(offset: Int) {
                        val client = URI(origin.url).toURL().openConnection() as HttpURLConnection
                        client.setRequestProperty("Range", "bytes=$offset-${offset+1023}")
                        try { assertEquals(1024, client.inputStream.use { it.readBytes().size }) }
                        finally { client.disconnect() }
                    }
                    readRange(0)
                    val startup = mode == PlanA25LoopbackOrigin.FaultMode.BEFORE_OUTPUT
                    assertEquals(startup, origin.gapInjected)
                    window.sample(false,40_000)
                    origin.outputAdvanced()
                    readRange(1024)
                    assertEquals(startup, origin.gapInjected)
                    window.sample(true,660_000)
                    window.sample(false,520_000)
                    readRange(2048)
                    window.sample(false,540_000)
                    assertArrayEquals(longArrayOf(20_000,if(startup)20_000 else 520_000,if(startup)180_000 else 660_000),origin.faultQueue)
                    assertEquals(if (startup) 0L else 2048L, origin.gapFileOffset)
                }
            }
        } finally { fixture.delete() }
    }

    @Test fun pacedDeliveryReportsObservedPayloadRate() {
        val fixture = File.createTempFile("a25-paced", ".mp4")
        val input = ByteArray(96_000) { (it % 251).toByte() }
        fixture.writeBytes(input)
        try {
            PlanA25LoopbackOrigin(fixture,bandwidthBps=1_536_000L).use { origin ->
                val client = URI(origin.url).toURL().openConnection() as HttpURLConnection
                client.connectTimeout=2_000
                client.readTimeout=3_000
                try {
                    assertArrayEquals(input,client.inputStream.use { it.readBytes() })
                    assertTrue(origin.measuredBandwidthBps in 900_000L..1_570_000L)
                    assertEquals(input.size.toLong(),origin.servedBytes)
                    assertFalse(origin.gapInjected)
                } finally { client.disconnect() }
            }
        } finally { fixture.delete() }
    }

    @Test fun outOfOrderIndexReadCannotMoveTheInjectedFault() {
        val fixture = File.createTempFile("a26-index", ".mp4")
        val input = ByteArray(180_000) { it.toByte() }
        fixture.writeBytes(input)
        try {
            PlanA25LoopbackOrigin(fixture).use { origin ->
                fun read(from: Int): ByteArray {
                    val c = URI(origin.url).toURL().openConnection() as HttpURLConnection
                    c.readTimeout=3000
                    c.setRequestProperty("Range","bytes=$from-")
                    return try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
                }
                assertEquals(5000,read(175000).size)
                assertFalse(origin.gapInjected)
                assertArrayEquals(input,read(0))
                assertEquals(90000L,origin.gapFileOffset)
                assertEquals(95000L,origin.gapAtBytes)
            }
        } finally { fixture.delete() }
    }

    @Test fun servesExactLocalRangesAndRejectsOtherPaths() {
        val fixture = File.createTempFile("a25-probe", ".mp4")
        val input = ByteArray(160_000) { (it % 253).toByte() }
        fixture.writeBytes(input)
        try {
            PlanA25LoopbackOrigin(fixture).use { origin ->
                val range = URI(origin.url).toURL().openConnection() as HttpURLConnection
                range.connectTimeout = 2000
                range.readTimeout = 2000
                range.setRequestProperty("Range", "bytes=80000-159999")
                assertEquals(206, range.responseCode)
                assertArrayEquals(input.copyOfRange(80000, 160000), range.inputStream.use { it.readBytes() })
                val invalid = URI(origin.url).resolve("/other.mp4").toURL().openConnection() as HttpURLConnection
                invalid.connectTimeout = 2000
                invalid.readTimeout = 2000
                assertEquals(404, invalid.responseCode)
                invalid.disconnect()
                range.disconnect()
            }
        } finally {
            fixture.delete()
        }
    }

    @Test fun controlledSendPauseStillDeliversTheCompleteInput() {
        val fixture = File.createTempFile("a25-gap", ".mp4")
        val input = ByteArray(180_000) { it.toByte() }
        fixture.writeBytes(input)
        try {
            PlanA25LoopbackOrigin(fixture).use { origin ->
                val client = URI(origin.url).toURL().openConnection() as HttpURLConnection
                client.connectTimeout = 2000
                client.readTimeout = 3000
                assertArrayEquals(input, client.inputStream.use { it.readBytes() })
                assertTrue(origin.gapInjected)
                assertTrue(origin.gapAtBytes >= input.size / 2)
                client.disconnect()
            }
        } finally {
            fixture.delete()
        }
    }

    @Test fun truncatedResponseCanBeResumedAtTheExactByte() {
        val fixture = File.createTempFile("a25-disconnect", ".mp4")
        val input = ByteArray(180_000) { (it % 251).toByte() }
        fixture.writeBytes(input)
        try {
            PlanA25LoopbackOrigin(fixture, disconnectOnce = true).use { origin ->
                val url = URI(origin.url).toURL()
                java.net.Socket(url.host, url.port).use { socket ->
                    socket.soTimeout = 2000
                    socket.getOutputStream().write("GET ${url.path} HTTP/1.1\r\nHost: ${url.host}\r\n\r\n".toByteArray())
                    val bytes = socket.getInputStream().readBytes()
                    val split = bytes.toString(Charsets.ISO_8859_1).indexOf("\r\n\r\n")
                    assertTrue(split >= 0)
                    val prefix = bytes.copyOfRange(split + 4, bytes.size)
                    assertTrue(prefix.size in 1 until input.size)
                    assertEquals(prefix.size.toLong(), origin.faultOffset)
                    assertEquals(-1L, origin.firstResumeOffset)
                    val resume = url.openConnection() as HttpURLConnection
                    resume.connectTimeout = 2000
                    resume.readTimeout = 2000
                    resume.setRequestProperty("Range", "bytes=${prefix.size}-")
                    assertEquals(206, resume.responseCode)
                    assertArrayEquals(input, prefix + resume.inputStream.use { it.readBytes() })
                    assertEquals(prefix.size.toLong(), origin.firstResumeOffset)
                    resume.disconnect()
                }
            }
        } finally {
            fixture.delete()
        }
    }
}
