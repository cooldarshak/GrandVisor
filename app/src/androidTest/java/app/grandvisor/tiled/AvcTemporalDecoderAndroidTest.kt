package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.VideoQuality
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.opengl.GLES20
import android.media.ImageReader
import android.os.Looper
import androidx.media3.common.Player
import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** One Android decode session per generated multiplex. This checks decoded
 * images and ordering only. Surface presentation and real-time speed are separate. */
@RunWith(AndroidJUnit4::class)
class AvcTemporalDecoderAndroidTest {
    @Test fun directPlaneCropStrideAndOwnership() {
        val input = java.nio.ByteBuffer.allocateDirect(24)
        val output = java.nio.ByteBuffer.allocateDirect(6)
        repeat(input.capacity()) { input.put(it, it.toByte()) }
        input.position(2)
        input.limit(23)
        assertTrue(NativeAvcSequence.copyPlane(input.slice(), output, 1, 1, 2, 2, 8, 2, 1))
        assertEquals(listOf(0,12,14,20,22,0), (0 until 6).map { output.get(it).toInt() })
        assertFalse(NativeAvcSequence.copyPlane(input, input, 0, 0, 2, 2, 8, 1, 0))
        assertFalse(NativeAvcSequence.copyPlane(input, output, 0, 0, 2, 2, 8, 1, 3))
        assertFalse(NativeAvcSequence.copyPlane(input, output, 0, 0, 2, 2, 8, 1, -1))
        assertEquals(listOf(0,12,14,20,22,0), (0 until 6).map { output.get(it).toInt() })
    }

    @Test fun batchPlaneCopyHonorsReadableWindowsAndRejectsPartialFrames() {
        val y = java.nio.ByteBuffer.allocateDirect(24)
        val chroma = java.nio.ByteBuffer.allocateDirect(8)
        for (i in 0 until y.capacity()) y.put(i, i.toByte())
        for (i in 0 until chroma.capacity()) chroma.put(i, i.toByte())
        val output = java.nio.ByteBuffer.allocateDirect(6)
        fun copy(vLimit: Int) = NativeAvcSequence.copyI420(y, chroma, chroma, output,
            2, 2, 2, 2, 4, 1, 4, 2, 4, 2, 2, 19, 0, 8, 1, vLimit)
        assertTrue(copy(8))
        assertEquals(listOf(12, 13, 16, 17, 6, 7), (0 until output.capacity()).map { output.get(it).toInt() })
        for (i in 0 until output.capacity()) output.put(i, 99.toByte())
        assertFalse(copy(7))
        assertEquals(List(6) { 99 }, (0 until output.capacity()).map { output.get(it).toInt() })
    }

    @Test fun twoCameras() = decode(2)
    @Test fun threeReorderedCameras() = decode(3,true)
    @Test fun fourCameras() = decode(4)

    @Test fun maplessTransportPlaylistsFeedOneDecoderAcrossSegmentBoundaries() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val sizes = listOf(352 to 288, 640 to 360)
        val choices = List(2) { camera ->
            val playlist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-PROGRAM-DATE-TIME:2024-01-01T00:00:00Z
                #EXTINF:1.0,
                avc-transport-0-$camera.ts
                #EXTINF:1.0,
                avc-transport-1-$camera.ts
                #EXT-X-ENDLIST
            """.trimIndent()
            val parsed = HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/$camera.m3u8"),
                playlist.byteInputStream()) as HlsMediaPlaylist
            AvcManifestBootstrap.validate(parsed, { true }, allowTransportStream = true)
            AvcHlsSegments.Choice(camera, parsed, sizes[camera])
        }
        val reader = CmafHttpReader {
            ByteArrayDataSource { uri -> assets.open(requireNotNull(uri.lastPathSegment)).use { it.readBytes() } }
        }
        val expected = assets.open("extract-50.sha256").bufferedReader().use { it.readLines() }
            .associate { line ->
                val (camera, width, height, time, hash) = line.split(' ')
                AvcSequenceDecoder.Output(time.toLong(), camera.toInt(), width.toInt(), height.toInt()) to hash
            }.toMutableMap()
        val decoder = ClearEmulatorCodecProof.avcDecoder()
        val owners = AvcCodecOwners()
        var rows = 0
        AvcHlsSegments(reader, 8L * 1024 * 1024, ahead = true, allowTransportStream = true, active = { true }).use { media ->
            val groups = media.groups(0, 2_000_000L) { startUs ->
                // The encoded fixture swaps camera resolutions in its second
                // window. Supply the exact offered dimensions for both.
                when (startUs) {
                    0L -> choices
                    1_000_000L -> choices.map { choice ->
                        AvcHlsSegments.Choice(choice.camera, choice.playlist, sizes[1 - choice.camera])
                    }
                    else -> error("Unexpected map-less fixture window")
                }
            }.onEach { lanes ->
                assertTrue(lanes.all { it.hasLimitedBt709(it.source.getTrackFormat(it.track)) })
            }
            AvcSequenceDecoder.play(groups, 640, 360, 32L * 1024 * 1024, { true },
                decoderName = decoder, owners = owners, lanes = choices.size) { time, frames ->
                assertEquals(rows * 20_000L, time)
                assertEquals(1L, requireNotNull(owners.activeGeneration()))
                assertEquals(listOf(0, 1), frames.map { it.stamp.camera })
                for (frame in frames) {
                    val hash = MessageDigest.getInstance("SHA-256").apply { update(frame.i420.duplicate()) }
                        .digest().joinToString("") { "%02x".format(it) }
                    assertEquals(requireNotNull(expected.remove(frame.stamp)), hash)
                }
                rows++
            }
        }
        assertEquals(100, rows)
        assertTrue(expected.isEmpty())
        assertEquals(0, owners.count)
        assertReleased(owners, interrupted = false)
    }

    @Test fun staggeredTransportGroupsKeepOriginalTimestampsOnOneDecoder() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val cameraPhaseUs = longArrayOf(0L, 7_000L)
        val durationUs = 1_000_000L
        val expected = assets.open("extract-50.sha256").bufferedReader().use { it.readLines() }
            .associate { line ->
                val (cameraText, width, height, time, hash) = line.split(' ')
                val camera = cameraText.toInt()
                AvcSequenceDecoder.Output(time.toLong() + cameraPhaseUs[camera], camera,
                    width.toInt(), height.toInt()) to hash
            }.toMutableMap()
        val owners = AvcCodecOwners()
        val planned = hashSetOf<AvcSequenceDecoder.Output>()
        val references = expected.toMap()
        val groups = mutableListOf<AvcSequenceDecoder.IndependentGroup>()
        val sourcePts = List(cameraPhaseUs.size) { mutableListOf<AvcSequenceDecoder.Output>() }
        val budget = 64L * 1024 * 1024
        try {
            for (group in 0..1) {
                for (camera in cameraPhaseUs.indices.reversed()) {
                    val bytes = assets.open("avc-transport-$group-$camera.ts").use { it.readBytes() }
                    val opened = AvcTransportInput.open(bytes, durationUs) { true }
                    val source = opened.source
                    val startUs = group * durationUs + cameraPhaseUs[camera]
                    val lane = AvcArchiveSamples.Lane(camera, source, 0, startUs)
                    groups.add(AvcSequenceDecoder.IndependentGroup(lane, startUs + durationUs))
                    assertEquals(1, opened.plan.groups.size)
                    val format = source.getTrackFormat(0)
                    for (pts in opened.relativePtsInDecodeOrder) {
                        sourcePts[camera].add(AvcSequenceDecoder.Output(startUs + pts, camera,
                            format.getInteger(android.media.MediaFormat.KEY_WIDTH),
                            format.getInteger(android.media.MediaFormat.KEY_HEIGHT)))
                    }
                }
            }
            val intervals = sourcePts.map { stamps ->
                val ordered = stamps.sortedBy { it.raceUs }
                // A later access unit, including the next IDR, closes each
                // tested interval. The final picture still enters the codec.
                val closed = ordered.zipWithNext().associate { (current, next) -> current to next.raceUs }
                stamps.filter { it in closed }.withIndex().sortedBy { it.value.raceUs }.map { (index, stamp) ->
                    AvcPhasedRows.Picture(stamp, closed.getValue(stamp), index)
                }
            }
            val programmePts = intervals.first().map { it.stamp.raceUs }.drop(1)
            val phasePlan = requireNotNull(AvcPhasedRows.plan(0, programmePts, intervals, budget))
            assertEquals(98, phasePlan.rows.size)
            assertNull(AvcPhasedRows.plan(0, programmePts, intervals, phasePlan.detachedBytes - 1))
            var presented = 0
            AvcFrameQueue.mapped(budget, app.grandvisor.MediaMemoryAccounting.process).use { queue ->
                queue.registerPhases(phasePlan.rows, phasePlan.detachedBytes)
                AvcSequenceDecoder.decodeIndependent(groups.asSequence(), 640, 360, budget,
                    { true }, ClearEmulatorCodecProof.avcDecoder(), owners,
                    register = { outputs ->
                        for (output in outputs) {
                            assertTrue(expected.contains(output))
                            assertTrue(planned.add(output))
                        }
                    }, afterRelease = {
                        queue.drain({ true }) { time, frames ->
                            val row = phasePlan.rows[presented++]
                            assertEquals(row.programmeUs, time)
                            assertEquals(row.shown, frames.map { it.stamp })
                            assertEquals(13_000L, time - frames[1].stamp.raceUs)
                            for (frame in frames) {
                                val actual = MessageDigest.getInstance("SHA-256").apply { update(frame.i420.duplicate()) }
                                    .digest().joinToString("") { "%02x".format(it) }
                                assertEquals(references[frame.stamp], actual)
                            }
                        }
                    }) { stamp, image ->
                    assertEquals(1L, requireNotNull(owners.activeGeneration()))
                    assertTrue(planned.remove(stamp))
                    assertEquals(stamp.toString(), requireNotNull(expected.remove(stamp)),
                        pixelHash(image, stamp.width, stamp.height))
                    queue.receive(stamp) { pixels -> AvcFrameQueue.copyImage(image, pixels) }
                }
                assertTrue(queue.empty)
            }
            assertEquals(phasePlan.rows.size, presented)
        } finally {
            groups.asReversed().forEach { it.lane.source.close() }
        }
        assertTrue(planned.isEmpty())
        assertTrue(expected.isEmpty())
        assertReleased(owners, interrupted = false)
    }

    @Test fun eightMixedCamerasChangeResolutionOnOneDecoder() = verifyMixedGroups(0..7, 0..7)

    @Test fun expandsFromTwoToEightMixedCamerasOnSameDecoderAtIdr() = verifyMixedGroups(0..1, 0..7)

    @Test fun removesFirstCameraAndKeepsTwoSurvivingCamerasOnSameDecoderAtIdr() =
        verifyMixedGroups(0..7, 1..2)

    @Test fun moves1080pBetweenCamerasInMixedWideHeaderGroupsOnOneDecoder() =
        verifyMixedGroups(0..3, 0..3, mixedHd = true)

    private fun verifyMixedGroups(first: IntRange, second: IntRange, mixedHd: Boolean = false) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val prefix = if (mixedHd) "avc-sequence-mixed-hd" else "avc-sequence"
        val reference = assets.open("$prefix.sha256").bufferedReader().use { it.readLines() }
        val expected = reference.associate { line ->
            val (camera, width, height, race, hash) = line.split(' ')
            AvcSequenceDecoder.Output(race.toLong(), camera.toInt(), width.toInt(), height.toInt()) to hash
        }.filterKeys { it.camera in (if (it.raceUs < 500_000L) first else second) }.toMutableMap()
        assertEquals(25 * (first.count() + second.count()), expected.size)
        if (mixedHd) {
            val sizes = listOf(1920 to 1080, 1280 to 720, 960 to 540, 1280 to 720)
            repeat(50) { frame ->
                repeat(4) { camera ->
                    val (width, height) = sizes[(camera + frame / 25) % sizes.size]
                    assertTrue(expected.containsKey(AvcSequenceDecoder.Output(frame * 20_000L, camera, width, height)))
                }
            }
        }
        val groups = listOf(first, second).asSequence().mapIndexed { i, cameras ->
            val wire = assets.open("$prefix-$i.bin").use { it.readBytes() }
            i * 500_000L to if (mixedHd || cameras.count() == 8) wire else selectCameras(wire, cameras)
        }
        val owners = AvcCodecOwners()
        // The raw picture oracle consumes each image immediately. This is a
        // packing ceiling, not a playback memory admission or throughput claim.
        val budget = (if (mixedHd) 160L else 16L) * 1024 * 1024
        AvcSequenceDecoder.decode(groups, if (mixedHd) 1920 else 320, if (mixedHd) 1080 else 180,
            budget, { true }, decoderName = ClearEmulatorCodecProof.avcDecoder(), owners = owners) { stamp, image ->
            assertEquals(1L, requireNotNull(owners.activeGeneration()))
            assertEquals(stamp.toString(), requireNotNull(expected.remove(stamp)),
                pixelHash(image, stamp.width, stamp.height))
        }
        assertTrue(expected.isEmpty())
        assertEquals(0, owners.count)
        assertReleased(owners, interrupted = false)
    }

    /** Keep complete camera records. The fixture contains an IDR at the
     * start of each lane, so the shortened group needs no new encoding. */
    private fun selectCameras(wire: ByteArray, cameras: IntRange): ByteArray {
        val input = java.nio.ByteBuffer.wrap(wire)
        check(input.int == 20_000)
        val pictures = input.int
        check(pictures == 25 && input.int == 8)
        val selected = java.nio.ByteBuffer.allocate(wire.size)
        selected.putInt(20_000).putInt(pictures).putInt(cameras.count())
        fun skipNal() {
            val size = input.int
            check(size in 1..input.remaining())
            input.position(input.position() + size)
        }
        repeat(8) { id ->
            val start = input.position()
            check(input.int == id)
            input.position(input.position() + 8) // Width and height.
            repeat(2) { skipNal() } // SPS and PPS.
            repeat(pictures) {
                input.int // Display order.
                val count = input.int
                check(count in 1..64)
                repeat(count) { skipNal() }
            }
            if (id in cameras) selected.put(wire, start, input.position() - start)
        }
        return selected.array().copyOf(selected.position())
    }

    @Test fun actualExtractorPtsDriveSynchronizedMixedResolutionFrames() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        for (rate in listOf(25, 50)) {
            val expected = assets.open("extract-$rate.sha256").bufferedReader().use { it.readLines() }
                .associate { line ->
                    val (lane, width, height, time, hash) = line.split(' ')
                    AvcSequenceDecoder.Output(time.toLong(), lane.toInt(), width.toInt(), height.toInt()) to hash
                }.toMutableMap()
            val sources = mutableListOf<MediaExtractor>()
            val files = mutableListOf<File>()
            try {
                val groups = (0..1).asSequence().map { g ->
                    (0..1).map { camera ->
                        val file = File.createTempFile("avc", ".mp4", instrumentation.targetContext.cacheDir)
                        files.add(file)
                        assets.open("extract-$rate-$g-$camera.mp4").use { input ->
                            file.outputStream().use { input.copyTo(it) }
                        }
                        val source = MediaExtractor()
                        sources.add(source)
                        source.setDataSource(file.absolutePath)
                        source.selectTrack(0)
                        AvcArchiveSamples.Lane(camera, source, 0, g * 1_000_000L)
                    }
                }
                var rows = 0
                AvcSequenceDecoder.play(groups, 640, 360, 32L * 1024 * 1024, { true },
                    decoderName = ClearEmulatorCodecProof.avcDecoder()) { time, frames ->
                    assertEquals(rows++ * 1_000_000L / rate, time)
                    assertEquals(listOf(0, 1), frames.map { it.stamp.camera })
                    for (frame in frames) {
                        val hash = MessageDigest.getInstance("SHA-256").apply { update(frame.i420.duplicate()) }.digest()
                            .joinToString("") { "%02x".format(it) }
                        assertEquals(requireNotNull(expected.remove(frame.stamp)), hash)
                    }
                }
                assertEquals(rate * 2, rows)
                assertTrue(expected.isEmpty())
            } finally {
                sources.forEach { it.release() }
                files.forEach { it.delete() }
            }
        }
        verifyLaterGopExpansion()
    }

    /** Exercise the decoder's suffix probe and live group iterator. The inputs
     * are local files, so this cannot establish HLS cache or runway eligibility. */
    private fun verifyLaterGopExpansion() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val expected = assets.open("suffix.sha256").bufferedReader().use { it.readLines() }
            .associate { line ->
                val (lane, width, height, time, hash) = line.split(' ')
                AvcSequenceDecoder.Output(time.toLong(), lane.toInt(), width.toInt(), height.toInt()) to hash
            }.toMutableMap()
        assertEquals(125, expected.size)
        val files = mutableListOf<File>()
        val live = mutableListOf<MediaExtractor>()
        val owners = AvcCodecOwners()
        val startUs = 2_000_000L
        val cutUs = 3_000_000L
        val endUs = 4_000_000L
        val budget = 32L * 1024 * 1024
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        val active = { SystemClock.elapsedRealtime() < deadline }
        fun open(camera: Int, sources: MutableList<MediaExtractor>): AvcArchiveSamples.Lane {
            val source = MediaExtractor()
            sources.add(source)
            source.setDataSource(files[camera].absolutePath)
            source.selectTrack(0)
            return AvcArchiveSamples.Lane(camera, source, 0, startUs)
        }
        fun advanceToCut(lane: AvcArchiveSamples.Lane) {
            repeat(25) { i ->
                assertEquals(if (i == 0) MediaExtractor.SAMPLE_FLAG_SYNC else 0, lane.source.sampleFlags)
                assertTrue(lane.source.advance())
            }
            assertEquals(cutUs, lane.offsetUs + lane.source.sampleTime)
            assertEquals(MediaExtractor.SAMPLE_FLAG_SYNC, lane.source.sampleFlags)
        }
        try {
            repeat(3) { camera ->
                val file = File.createTempFile("avc-suffix", ".mp4", instrumentation.targetContext.cacheDir)
                files.add(file)
                assets.open("suffix-$camera.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
            }
            val prefix = listOf(open(0, live), open(1, live))
            AvcSequenceDecoder.prime(prefix, 3, 640, 360, budget, active).use { primed ->
                val target = prefix + open(2, live).also { advanceToCut(it) }
                fun probe(end: Long): Boolean {
                    val disposable = mutableListOf<MediaExtractor>()
                    try {
                        val clones = target.map { open(it.camera, disposable).also(::advanceToCut) }
                        val accepted = AvcSequenceDecoder.preflightLaterGop(clones, primed, cutUs, end,
                            40_000L, 640, 360, budget, active)
                        if (accepted) assertTrue(disposable.all { it.sampleTrackIndex == -1 })
                        return accepted
                    } finally {
                        disposable.forEach { it.release() }
                    }
                }
                val suffix = sequence {
                    // Only probe after the prefix slices have left the shared scratch.
                    assertTrue(owners.singleRunning())
                    assertFalse(probe(endUs + 40_000L))
                    assertTrue(probe(endUs))
                    for (lane in target) {
                        assertEquals(cutUs, lane.offsetUs + lane.source.sampleTime)
                        assertEquals(MediaExtractor.SAMPLE_FLAG_SYNC, lane.source.sampleFlags)
                    }
                    yield(target)
                }
                var rows = 0
                AvcSequenceDecoder.play(suffix, 640, 360, budget, active,
                    decoderName = ClearEmulatorCodecProof.avcDecoder(), owners = owners,
                    lanes = 3, primed = primed) { time, frames ->
                    assertEquals(1L, requireNotNull(owners.activeGeneration()))
                    assertEquals(startUs + rows++ * 40_000L, time)
                    assertEquals(if (time < cutUs) listOf(0, 1) else listOf(0, 1, 2), frames.map { it.stamp.camera })
                    for (frame in frames) {
                        assertEquals(time, frame.stamp.raceUs)
                        val hash = MessageDigest.getInstance("SHA-256").apply { update(frame.i420.duplicate()) }
                            .digest().joinToString("") { "%02x".format(it) }
                        assertEquals(frame.stamp.toString(), requireNotNull(expected.remove(frame.stamp)), hash)
                    }
                }
                assertEquals(50, rows)
                assertTrue(expected.isEmpty())
                assertTrue(live.all { it.sampleTrackIndex == -1 })
                assertReleased(owners, interrupted = false)
            }
        } finally {
            live.forEach { it.release() }
            files.forEach { it.delete() }
        }
    }

    private fun assertReleased(owners: AvcCodecOwners, interrupted: Boolean) {
        val report = owners.report(1L)
        val fields = report.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        fun count(key: String) = fields.getValue(key).toLong()
        assertEquals(report, 1L, count("generation"))
        assertEquals(report, 1L, count("terminalGeneration"))
        assertEquals(report, 0L, count("owned"))
        assertEquals(report, 0L, count("running"))
        assertEquals(report, 0L, count("releaseFailures"))
        assertEquals(report, 0L, count("unmatchedOutput"))
        assertTrue(report, count("outputAcquired") > 0)
        assertEquals(report, count("outputAcquired"), count("outputReturned"))
        // Cancellation can retire one input slot between dequeue and queue.
        val pending = count("inputAcquired") - count("inputQueued")
        assertTrue(report, pending == 0L || interrupted && pending == 1L)
        assertEquals(report, interrupted.toString(), fields["terminalInterruptedOrFailed"])
        assertEquals(report, "true", fields["terminalReleased"])
    }

    @Test fun cancelledPresentationJoinsCodecProducerBeforeExtractorTeardown() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val clock = steppedClock(AtomicLong(0))
        val files = mutableListOf<File>()
        val extractors = mutableListOf<MediaExtractor>()
        val owners = AvcCodecOwners()
        val stop = java.util.concurrent.CancellationException("fixture stopped at first presentation")
        var producer: Thread? = null
        try {
            val lanes = (0..1).map { camera ->
                val file = File.createTempFile("avc", ".mp4", instrumentation.targetContext.cacheDir)
                files.add(file)
                instrumentation.context.assets.open("extract-25-0-$camera.mp4").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                val extractor = MediaExtractor()
                extractors.add(extractor)
                extractor.setDataSource(file.absolutePath)
                extractor.selectTrack(0)
                AvcArchiveSamples.Lane(camera, extractor, 0, 0L)
            }
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            try {
                AvcSequenceDecoder.play(sequenceOf(lanes), 640, 360, 32L * 1024 * 1024,
                    { SystemClock.elapsedRealtime() < deadline }, clock = clock, owners = owners, lanes = 2,
                    decoderName = ClearEmulatorCodecProof.avcDecoder(), onCodecGeneration = { producer = Thread.currentThread() }) { time, frames ->
                    assertEquals(0L, time)
                    assertEquals(listOf(0, 1), frames.map { it.stamp.camera })
                    assertNotSame(Thread.currentThread(), requireNotNull(producer))
                    assertTrue(owners.singleRunning())
                    throw stop
                }
                fail("First presentation was never reached")
            } catch (failure: java.util.concurrent.CancellationException) {
                assertSame(stop, failure)
            }
            assertFalse(requireNotNull(producer).isAlive)
            assertReleased(owners, interrupted = true)
        } finally {
            clock.close()
            extractors.forEach { it.release() }
            files.forEach { it.delete() }
        }
    }

    private fun steppedClock(position: AtomicLong): AvcProgrammeClock {
        // A paused player with a stepped replay position makes the GL test
        // independent of emulator speed. Only its application looper can read it.
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            check(Looper.myLooper() == Looper.getMainLooper())
            when (method.name) {
                "getApplicationLooper" -> Looper.getMainLooper()
                "getPlaybackState" -> Player.STATE_READY
                "getCurrentPosition" -> position.get()
                "isPlaying" -> false
                "getPlayerError", "addListener", "removeListener" -> null
                else -> error(method.name)
            }
        } as Player
        lateinit var clock: AvcProgrammeClock
        InstrumentationRegistry.getInstrumentation().runOnMainSync { clock = AvcProgrammeClock(player) }
        return clock
    }

    @Test fun audioPositionDrivesOneSwapForTwoIndependentPictures() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val position = AtomicLong(0)
        val clock = steppedClock(position)
        // Keep both cameras visible when the backing buffer is half the canvas.
        val scene = VideoScene(640f, 288f, 320, 144, 2, listOf(
            VideoWindow(1, 0, 0f, 0f, 320f, 288f, 0f),
            VideoWindow(2, 1, 320f, 0f, 320f, 288f, 1f)))
        val assets = instrumentation.context.assets
        val readerSource = CmafHttpReader {
            ByteArrayDataSource { uri -> assets.open(requireNotNull(uri.lastPathSegment)).use { it.readBytes() } }
        }
        val readBudget = 8L * 1024 * 1024
        val measurements = mutableListOf<Int>()
        lateinit var segments: AvcHlsSegments
        segments = AvcHlsSegments(readerSource, readBudget, ahead = true, timing = { camera, cadence, frames ->
            // Lookahead has already submitted the optional work when the consumer
            // opens the incumbent pair. Exercise a ready offer, independent of
            // emulator scheduling. This is not a real-time or network test.
            if (camera == 0 && measurements.isNotEmpty()) segments.awaitOptionalReadsForTest()
            assertEquals(40_000L, cadence)
            assertEquals(25, frames)
            measurements.add(camera)
        }) { clock.valid }
        var primed: AvcSequenceDecoder.PrimedInput? = null
        try {
            val lanes = (0..1).map { camera ->
                fun parse(name: String) = assets.open(name).use {
                    HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/$name"), it)
                }
                val master = parse("switch-$camera.m3u8") as HlsMultivariantPlaylist
                val height = if (camera == 0) 360 else 180
                val playlist = parse("switch-$camera-$height.m3u8") as HlsMediaPlaylist
                val format = master.variants.single { it.format.height == height }.format
                AvcRenditions(camera, master, playlist, AvcRenditions.Size(format.width,format.height,
                    format.peakBitrate), if (camera == 0) VideoQuality.P360 else VideoQuality.P270, 40000)
            }
            val limits = AvcRenditions.envelopes(lanes).first()
            fun plan(cursor: Long) = lanes.mapIndexed { i, lane ->
                val high = if (i == 0) cursor < 2_000_000 else cursor >= 1_000_000
                lane.plan(if (high) VideoQuality.P360 else VideoQuality.P270,
                    limits[i], readerSource, active = { clock.valid }) { clock.valid }
            }
            val groups = segments.groups(0, 3_000_000, select = ::plan)
            val swaps = mutableListOf<Pair<Long, List<Int>>>()
            val owners = AvcCodecOwners()
            ImageReader.newInstance(320, 144, PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN).use { reader ->
                val deadline = SystemClock.elapsedRealtime() + 30_000L
                var frames = 0
                val active = { SystemClock.elapsedRealtime() < deadline }
                val budget = 32L * 1024 * 1024
                val iterator = groups.iterator()
                primed = AvcSequenceDecoder.prime(iterator.next(), 2, 640, 360, budget, active)
                segments.boundReads(readBudget, allowQualityOverlap = true)
                segments.enableLookahead()
                var presentationStamp = 0L
                val receipts = AvcSurfaceFrames()
                AvcSceneSink.play(iterator.asSequence(), listOf(0, 1), reader.surface, { scene }, clock,
                    640, 360, budget, active, { error("Unexpected late row at $it") },
                    decoderName = ClearEmulatorCodecProof.avcDecoder(), primed = primed, owners = owners, onSizeChange = { time, sizes ->
                        swaps.add(time to sizes.map { it.second })
                    }, checkPixels = true, presentedStamp = { timestamp, time, pixels ->
                        assertEquals(3, requireNotNull(pixels).decoded)
                        assertTrue(timestamp > presentationStamp)
                        presentationStamp = timestamp
                        receipts.commit(timestamp, time)
                    }) { time ->
                    assertEquals(position.get() * 1000, time)
                    GLES20.glFinish()
                    val imageDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 3_000L)
                    var picture = reader.acquireNextImage()
                    while ((picture == null || picture.timestamp < presentationStamp) &&
                        SystemClock.elapsedRealtime() < imageDeadline) {
                        picture?.close()
                        SystemClock.sleep(1)
                        picture = reader.acquireNextImage()
                    }
                    requireNotNull(picture) { "No image for AVC replay time $time at stamp $presentationStamp" }.use { image ->
                        assertEquals("Image matched to AVC replay time $time", presentationStamp, image.timestamp)
                        assertEquals(time, receipts.positionAt(image.timestamp))
                        val plane = image.planes.single()
                        assertEquals(4, plane.pixelStride)
                        val data = plane.buffer
                        fun colors(left: Int) = (4 until 160 step 8).map { x ->
                            data.getInt(data.position() + plane.rowStride * 40 + (left + x) * plane.pixelStride)
                        }
                        val a = colors(0)
                        val b = colors(160)
                        val distinctA = a.distinct().size
                        val distinctB = b.distinct().size
                        assertTrue("AVC time=$time stamp=${image.timestamp} colors=$distinctA/$distinctB " +
                            "stride=${plane.rowStride} crop=${image.cropRect} a=$a b=$b",
                            distinctA > 2 && distinctB > 2 && a != b)
                    }
                    frames++
                    position.addAndGet(40)
                }
                assertEquals(75, frames)
                assertEquals(listOf(0L to listOf(360,180), 1_000_000L to listOf(360,360),
                    2_000_000L to listOf(180,360)), swaps)
                // Two incumbents per parent, then the accepted replacement
                // measurement for camera 1 at 1s and camera 0 at 2s.
                assertEquals(listOf(0, 1, 0, 1, 1, 0, 1, 0), measurements)
                val installed = plan(2_000_000)
                assertTrue(installed.all { it.change == null })
                assertEquals(listOf(180, 360), installed.map { it.size?.second })
                assertReleased(owners, interrupted = false)
            }
        } finally {
            primed?.close()
            clock.close()
            segments.close()
        }
        verifyTextureConsumerDetectsBlackOnboard(scene)
    }

    private fun verifyTextureConsumerDetectsBlackOnboard(scene: VideoScene) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(android.content.Intent(
            instrumentation.targetContext, app.grandvisor.scene.SingleDecoderSceneTestActivity::class.java
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            as app.grandvisor.scene.SingleDecoderSceneTestActivity
        val available = java.util.concurrent.CountDownLatch(1)
        val updates = java.util.concurrent.Semaphore(0)
        lateinit var texture: android.view.TextureView
        val pixels = AvcTexturePixels()
        try {
            instrumentation.runOnMainSync {
                texture = android.view.TextureView(activity).apply {
                    isOpaque = false
                    // The production probe must work while the incumbent covers incoming video.
                    alpha = 1f / 255f
                    surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(t: android.graphics.SurfaceTexture, w: Int, h: Int) {
                            available.countDown()
                        }
                        override fun onSurfaceTextureSizeChanged(t: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
                        override fun onSurfaceTextureDestroyed(t: android.graphics.SurfaceTexture) = true
                        override fun onSurfaceTextureUpdated(t: android.graphics.SurfaceTexture) { updates.release() }
                    }
                }
                activity.root.addView(texture, android.widget.FrameLayout.LayoutParams(320, 144))
            }
            assertTrue(available.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val grid = AvcPictureGrid(scene)
            val surface = android.view.Surface(requireNotNull(texture.surfaceTexture))
            try {
                fun drawAndCopy(right: Int, expected: Int): Int {
                    updates.drainPermits()
                    val canvas = surface.lockCanvas(null)
                    try {
                        canvas.drawColor(android.graphics.Color.RED)
                        val paint = android.graphics.Paint().apply { color = right }
                        canvas.drawRect(canvas.width / 2f, 0f, canvas.width.toFloat(), canvas.height.toFloat(), paint)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                    val deadline = SystemClock.elapsedRealtime() + 5_000L
                    var mask: Int? = null
                    while (SystemClock.elapsedRealtime() < deadline &&
                        updates.tryAcquire((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0),
                            java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        instrumentation.runOnMainSync { mask = pixels.read(texture, grid) }
                        if (mask == expected) return expected
                    }
                    error("The updated TextureView did not produce tile mask $expected (last $mask)")
                }
                assertEquals(3, drawAndCopy(android.graphics.Color.GREEN, 3))
                val black = drawAndCopy(android.graphics.Color.BLACK, 1)
                assertEquals(1, black)
                val health = AvcPictureHealth()
                assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, black, 10))
                assertEquals(AvcPictureHealth.Verdict.BLACK, health.observe(3, black, 1_010))
            } finally {
                surface.release()
            }
        } finally {
            instrumentation.runOnMainSync {
                pixels.close()
                activity.finish()
            }
            assertTrue(activity.awaitDestroyed())
        }
    }

    private fun decode(lanes: Int) {
        decode(lanes,false)
        decode(lanes,true)
    }

    private fun decode(lanes:Int, reordered:Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val path = if (reordered) "avc-ipb-$lanes" else "avc-temporal-$lanes"
        val expected = assets.open("$path.sha256").bufferedReader().use { it.readLines() }
        assertEquals(50 * lanes, expected.size)
        val file = File.createTempFile(path, ".mp4", instrumentation.targetContext.cacheDir)
        val extractor = MediaExtractor()
        try {
            val packets = ArrayList<ByteArray>()
            val timestamps=LongArray(expected.size)
            val format = if (reordered) {
                assets.open("$path.bin").use { stream ->
                    val input=java.io.DataInputStream(stream)
                    repeat(2+expected.size) { packet ->
                        if (packet>=2) timestamps[packet-2]=input.readLong()
                        val length=input.readInt()
                        require(length in 1..1_048_576)
                        packets.add(ByteArray(length).also { input.readFully(it) })
                    }
                    assertEquals(-1,input.read())
                }
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,128,96).apply {
                    setByteBuffer("csd-0",java.nio.ByteBuffer.wrap(packets[0]))
                    setByteBuffer("csd-1",java.nio.ByteBuffer.wrap(packets[1]))
                }
            } else {
                assets.open("$path.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
                extractor.setDataSource(file.path)
                assertEquals(1, extractor.trackCount)
                extractor.selectTrack(0)
                extractor.getTrackFormat(0)
            }
            var sent=0
            assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, format.getString(MediaFormat.KEY_MIME))
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val decoder = ClearEmulatorCodecProof.avcDecoder()?.let(MediaCodec::createByCodecName)
                ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                val deadline = SystemClock.elapsedRealtime() + 30_000
                var ended = false
                var seen = 0
                while (true) {
                    check(SystemClock.elapsedRealtime() < deadline) { "Timed out after $seen pictures" }
                    if (!ended) {
                        val slot = decoder.dequeueInputBuffer(5000)
                        if (slot >= 0) {
                            val buffer = requireNotNull(decoder.getInputBuffer(slot))
                            val size = if (reordered) {
                                buffer.clear()
                                packets.getOrNull(sent+2)?.also { buffer.put(it) }?.size ?: -1
                            } else extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                ended = true
                                decoder.queueInputBuffer(slot, 0, 0, 1_000_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            } else if (reordered) {
                                // Queue the native writer's timestamps, then independently
                                // check presentation order and pixels at decoder output.
                                decoder.queueInputBuffer(slot,0,size,timestamps[sent],0)
                                sent++
                            } else {
                                decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val slot = decoder.dequeueOutputBuffer(info, 5000)
                    if (slot < 0) continue
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val label = "camera ${seen % lanes} picture ${seen / lanes}"
                            assertEquals(label, seen * 20_000L / lanes, info.presentationTimeUs)
                            requireNotNull(decoder.getOutputImage(slot)).use { image ->
                                assertEquals(label, expected[seen], pixelHash(image))
                            }
                            seen++
                        }
                    } finally {
                        decoder.releaseOutputBuffer(slot, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                assertEquals(expected.size, seen)
                decoder.stop()
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
            file.delete()
        }
    }

    private fun pixelHash(image: Image, expectedWidth: Int = 128, expectedHeight: Int = 96): String {
        assertEquals(ImageFormat.YUV_420_888, image.format)
        val crop = image.cropRect
        assertEquals(expectedWidth, crop.width())
        assertEquals(expectedHeight, crop.height())
        val digest = MessageDigest.getInstance("SHA-256")
        val row = ByteArray(crop.width())
        image.planes.forEachIndexed { index, plane ->
            val sub = if (index == 0) 1 else 2
            val width = crop.width() / sub
            val data = plane.buffer.duplicate()
            val origin = data.position() + crop.top / sub * plane.rowStride + crop.left / sub * plane.pixelStride
            for (y in 0 until crop.height() / sub) {
                val start = origin + y * plane.rowStride
                if (plane.pixelStride == 1) {
                    data.position(start)
                    data.get(row, 0, width)
                } else {
                    for (x in 0 until width) row[x] = data.get(start + x * plane.pixelStride)
                }
                digest.update(row, 0, width)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
