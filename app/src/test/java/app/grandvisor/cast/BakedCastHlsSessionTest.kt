package app.grandvisor.cast

import java.net.InetAddress
import java.net.URL
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class BakedCastHlsSessionTest {
    @Test fun wirelessHandbackUsesTheFirstPublishedKeyframeAndAvailableRunway() {
        assertEquals(66_175L, bakedPresentationSourcePositionMs(60_000L, 175_000L, 12_000_000L, 6_000L, 4_000L))
        assertNull(bakedPresentationSourcePositionMs(60_000L, 175_000L, 12_000_000L, 9_000L, 4_000L))
        assertNull(bakedPresentationSourcePositionMs(60_000L, 175_000L, 12_000_000L, 12_000L, 0L))
        assertNull(bakedPresentationSourcePositionMs(60_000L, 175_000L, 12_000_000L, Long.MAX_VALUE, 0L))
    }

    @Test fun startupRequiresThreeAdvertisedTargetDurations() {
        assertFalse(BakedCastStartupPolicy.ready(3, 3_000_000L))
        assertFalse(BakedCastStartupPolicy.ready(11, 11_999_999L))
        assertFalse(BakedCastStartupPolicy.ready(2, 12_000_000L))
        assertTrue(BakedCastStartupPolicy.ready(12, 12_000_000L))
    }

    @Test
    fun playlistRollsAndPublishesMuxedVideoAndCommentary() {
        // These payloads exercise transport framing and sequence retention.
        val video = byteArrayOf(0, 0, 0, 1, 0x65)
        val audio = BakedAacAdts.wrap(byteArrayOf(1), 48_000, 2)
        var clock = 0L
        BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress(), nowUs = { clock }).use { session ->
            repeat(32) { index ->
                clock = index * 1_000_000L
                val time = index * 1_000_000L
                val phase=session.append(listOf(
                    BakedCastTransportStream.Sample(time, video, video = true, keyFrame = true),
                    BakedCastTransportStream.Sample(time, audio, video = false),
                ), 1_000_000L)
                assertTrue(phase.muxNs>=0L&&phase.publicationNs>=phase.diskWriteNs)
                if(index<20)assertEquals(0L,phase.diskWriteNs) else assertTrue(phase.diskWriteNs>0L)
            }
            val playlist = URL(session.url).readText()
            assertTrue(playlist.contains("#EXT-X-MEDIA-SEQUENCE:12"))
            assertTrue(playlist.contains("view-31.ts"))
            assertFalse(playlist.contains("view-11.ts"))
            assertEquals(0L, session.sequenceStartMs(0))
            assertEquals(12_000L, session.sequenceStartMs(12))
            assertEquals(31_000L, session.sequenceStartMs(31))
            assertEquals(20_000_000L, session.advertisedDurationUs)
            // Removed at t=20s, promised through t=41s. At t=31s a new GET must work.
            assertTrue(URL(URL(session.url), "view-0.ts").readBytes().isNotEmpty())
            val segment = URL(URL(session.url), "view-11.ts").readBytes()
            assertEquals(0, segment.size % 188)
            val pids = (segment.indices step 188).map { offset ->
                assertEquals(0x47, segment[offset].toInt() and 255)
                ((segment[offset + 1].toInt() and 31) shl 8) or (segment[offset + 2].toInt() and 255)
            }
            assertEquals(listOf(0, 0x1000, 0x100, 0x101), pids)
            session.end()
            assertTrue(URL(session.url).readText().contains("#EXT-X-ENDLIST"))
        }
    }

    @Test fun endBeforeFirstSegmentCannotBeReopened() {
        BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress()).use { session ->
            session.end()
            session.end()
            assertEquals(0L, session.advertisedDurationUs)
            val sample = BakedCastTransportStream.Sample(0, byteArrayOf(0, 0, 0, 1, 0x65), true, true)
            org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                session.append(listOf(sample), 1_000_000L)
            }
        }
    }

    @Test fun unevenSegmentsRetainAndAdvertiseRoundedWindows() {
        val video = byteArrayOf(0, 0, 0, 1, 0x65)
        val audio = BakedAacAdts.wrap(byteArrayOf(1), 48_000, 2)
        var time = 0L
        BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress(), nowUs = { time }).use { session ->
            repeat(16) {
                session.append(listOf(
                    BakedCastTransportStream.Sample(time, video, true, true),
                    BakedCastTransportStream.Sample(time, audio, false),
                ), 3_000_000L)
                time += 3_000_000L
            }
            val url = URL(session.url)
            assertEquals(21_000_000L, session.advertisedDurationUs)
            assertTrue(url.readText().contains("#EXT-X-MEDIA-SEQUENCE:9"))
            assertEquals(27_000L, session.sequenceStartMs(9))
            assertTrue(URL(url, "view-6.ts").readBytes().isNotEmpty())
            assertTrue(URL(url, "view-5.ts").readBytes().isNotEmpty())
            session.end()
            assertTrue(url.readText().contains("#EXT-X-ENDLIST"))
        }
    }

    @Test fun promisedLifetimeUsesWallClockAndAllowsNewRangeReaders() {
        val samples = listOf(BakedCastTransportStream.Sample(0, byteArrayOf(0, 0, 0, 1, 0x65), true, true),
            BakedCastTransportStream.Sample(0, BakedAacAdts.wrap(byteArrayOf(1), 48_000, 2), false))
        val clock = java.util.concurrent.atomic.AtomicLong(0L)
        BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress(), nowUs = clock::get).use { session ->
            fun append() = session.append(samples, 1_000_000L)
            repeat(20) { clock.set(it * 666_667L); append() }
            val uri = URL(URL(session.url), "view-0.ts")
            val expected = uri.readBytes()
            clock.set(14_000_000L); append() // remove first URI at this serving-clock instant
            clock.set(34_999_999L); append()
            assertTrue(uri.readBytes().contentEquals(expected))
            val range = uri.openConnection() as java.net.HttpURLConnection
            try {
                range.setRequestProperty("Range", "bytes=1-5")
                assertEquals(206, range.responseCode)
                assertTrue(range.inputStream.use { it.readBytes() }.contentEquals(expected.copyOfRange(1, 6)))
            } finally { range.disconnect() }
            clock.set(35_000_000L)
            // No subsequent playlist publication is necessary for expiry.
            assertTrue(runCatching { uri.readBytes() }.isFailure)
            append()
            assertTrue(runCatching { uri.readBytes() }.isFailure)
        }
    }

    @Test fun expiredUnpinnedDiskQuotaCanBeReusedBeforeNextPublication() {
        val parent = Files.createTempDirectory("baked-expiry-quota").toFile()
        val samples = listOf(BakedCastTransportStream.Sample(0, byteArrayOf(0,0,0,1,0x65), true,true),
            BakedCastTransportStream.Sample(0,BakedAacAdts.wrap(byteArrayOf(1),48_000,2),false))
        val size = BakedCastTransportStream().segment(samples).size.toLong()
        val clock = java.util.concurrent.atomic.AtomicLong(0L)
        val disk = BakedCastDiskStore(parent, maxBytes = size, maxFiles = 1)
        try {
            BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress(), nowUs = clock::get, diskStore = disk).use { session ->
                repeat(21) { session.append(samples, 1_000_000L) }
                assertEquals(size, disk.bytesInUse())
                val playlist = URL(session.url)
                // A Content-Length HTTP reader can return before the server
                // exits its finally block. This test requires an UNPINNED
                // extent, so consume the real socket through EOF. The server
                // closes the socket only after releasing its read lease.
                repeat(16) { index ->
                    val old=URL(playlist,"view-$index.ts")
                    assertEquals(size,readCompletedHttpBody(old).size.toLong())
                    clock.set((index+1)*21_000_000L)
                    session.append(samples,1_000_000L)
                    assertEquals(size,disk.bytesInUse())
                    assertTrue(runCatching { old.readBytes() }.isFailure)
                    assertTrue(playlist.readText().contains("#EXT-X-MEDIA-SEQUENCE:${index+2}\n"))
                }
                assertEquals(size,readCompletedHttpBody(URL(playlist,"view-16.ts")).size.toLong())
            }
        } finally { parent.deleteRecursively() }
    }

    private fun readCompletedHttpBody(url: URL): ByteArray {
        return java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(url.host,url.port),5000)
            socket.soTimeout=5000
            socket.getOutputStream().apply {
                write("GET ${url.file} HTTP/1.1\r\nHost: ${url.host}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            val raw=socket.getInputStream().readBytes() // Actual EOF, not Content-Length completion.
            val text=raw.toString(Charsets.ISO_8859_1)
            val split=text.indexOf("\r\n\r\n")
            assertTrue("Complete successful HTTP response required",split>0&&text.startsWith("HTTP/1.1 200 OK\r\n"))
            val length=text.substring(0,split).lineSequence().first{it.startsWith("Content-Length:",ignoreCase=true)}
                .substringAfter(':').trim().toInt()
            val body=raw.copyOfRange(split+4,raw.size)
            assertEquals(length,body.size)
            body
        }
    }

    @Test fun quotaRefusalDoesNotReplacePreviouslyAdvertisedPlaylist() {
        val parent = Files.createTempDirectory("baked-quota-test").toFile()
        val disk = BakedCastDiskStore(parent, maxBytes = 1)
        val samples = listOf(BakedCastTransportStream.Sample(0, byteArrayOf(0, 0, 0, 1, 0x65), true, true),
            BakedCastTransportStream.Sample(0, BakedAacAdts.wrap(byteArrayOf(1), 48_000, 2), false))
        try {
            BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress(), diskStore = disk).use { session ->
                repeat(20) { session.append(samples, 1_000_000L) }
                val url = URL(session.url)
                val before = url.readText()
                org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    session.append(samples, 1_000_000L)
                }
                org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                    session.append(samples, 1_000_000L)
                }
                assertEquals(before, url.readText())
                assertTrue(URL(url, "view-0.ts").readBytes().isNotEmpty())
                assertEquals(0L, disk.bytesInUse())
                session.end()
                val terminal = url.readText()
                assertEquals(before + "#EXT-X-ENDLIST\n", terminal)
                assertEquals(20_000L, session.terminalHoldMs())
                session.end()
                assertEquals(terminal, url.readText())
                assertTrue(URL(url, "view-0.ts").readBytes().isNotEmpty())
            }
        } finally { parent.deleteRecursively() }
    }

    @Test fun terminalHoldIncludesPreviouslyRemovedUriPromises() {
        var clock = 0L
        val samples = listOf(BakedCastTransportStream.Sample(0, byteArrayOf(0,0,0,1,0x65), true, true),
            BakedCastTransportStream.Sample(0, BakedAacAdts.wrap(byteArrayOf(1),48_000,2),false))
        BakedCastHlsSession("127.0.0.1", InetAddress.getLoopbackAddress(), nowUs = { clock }).use { session ->
            repeat(20) { session.append(samples, 1_000_000L) }
            clock = 5_000_000L
            session.append(samples, 1_000_000L)
            session.end()
            assertEquals(21_000L, session.terminalHoldMs())
            clock += 10_000_000L
            assertEquals(20_000L, session.terminalHoldMs())
        }
    }

    @Test fun invalidAdtsLengthIsRejectedBeforeMux() {
        val video = BakedCastTransportStream.Sample(0, byteArrayOf(0,0,0,1,0x65), true, true)
        val audio = BakedAacAdts.wrap(byteArrayOf(1,2,3),48_000,2)
        val muxer = BakedCastTransportStream()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            muxer.segment(listOf(video,BakedCastTransportStream.Sample(0,audio.copyOf(audio.size-1),false)))
        }
        assertEquals(0,muxer.segment(listOf(video,BakedCastTransportStream.Sample(0,audio,false))).size%188)
    }

    @Test
    fun ffmpegDecodesBothTracksFromTheSameTransportStream() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val directory = Files.createTempDirectory("pitwall-baked-test").toFile()
        try {
            val video = directory.resolve("picture.h264")
            val audio = directory.resolve("commentary.aac")
            val output = directory.resolve("segment.ts")
            ffmpeg("-f", "lavfi", "-i", "testsrc2=size=128x72:rate=25", "-frames:v", "1",
                "-c:v", "libx264", "-f", "h264", video.path)
            ffmpeg("-f", "lavfi", "-i", "sine=frequency=600:sample_rate=48000", "-frames:a", "8",
                "-c:a", "aac", "-f", "adts", audio.path)
            // FFmpeg may flush more than one ADTS frame, even with -frames:a 1.
            // Each mux sample is one access unit, never the whole ADTS file.
            val audioBytes = audio.readBytes()
            val audioSamples = mutableListOf<BakedCastTransportStream.Sample>()
            var at = 0
            while (at < audioBytes.size) {
                assertTrue(audioBytes.size - at >= 7)
                assertEquals(255, audioBytes[at].toInt() and 255)
                assertEquals(240, audioBytes[at + 1].toInt() and 246)
                assertEquals(3, (audioBytes[at + 2].toInt() ushr 2) and 15) // 48 kHz
                assertEquals(0, audioBytes[at + 6].toInt() and 3) // one raw data block
                val size = ((audioBytes[at + 3].toInt() and 3) shl 11) or
                    ((audioBytes[at + 4].toInt() and 255) shl 3) or
                    ((audioBytes[at + 5].toInt() and 255) ushr 5)
                val header = if (audioBytes[at + 1].toInt() and 1 != 0) 7 else 9
                assertTrue(size > header && size <= audioBytes.size - at)
                audioSamples += BakedCastTransportStream.Sample(
                    audioSamples.size * 1024L * 1_000_000L / 48_000L,
                    audioBytes.copyOfRange(at, at + size), video = false)
                at += size
            }
            assertEquals(audioBytes.size, at)
            assertTrue(audioSamples.size >= 8)
            val muxer = BakedCastTransportStream()
            val videoBytes = video.readBytes()
            val videoSamples = (0..3).map { i ->
                BakedCastTransportStream.Sample(i * 40_000L, videoBytes, video = true, keyFrame = true)
            }
            output.writeBytes(muxer.segment(videoSamples + audioSamples))
            ffmpeg("-xerror", "-f", "mpegts", "-i", output.path, "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-")
        } finally { directory.deleteRecursively() }
    }

    private fun ffmpeg(vararg arguments: String) {
        val process = ProcessBuilder(listOf("ffmpeg", "-nostdin", "-v", "error") + arguments)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
    }
}
