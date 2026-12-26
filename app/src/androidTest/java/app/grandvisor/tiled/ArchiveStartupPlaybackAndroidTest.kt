package app.grandvisor.tiled

import android.graphics.ImageFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal data class ClearArchivePlaybackFixture(val init: ByteArray, val media: List<ByteArray>, val playlist: HlsMediaPlaylist)
internal fun clearArchivePlaybackFixture(dir: File, repetitions: Int = 1,
    asset: String = "hevc_tizen_cmaf_grid.mp4"): ClearArchivePlaybackFixture {
    val instrument = InstrumentationRegistry.getInstrumentation()
    val bytes = instrument.context.assets.open(asset).use { it.readBytes() }
    val boxes = mutableListOf<Triple<String, Int, Int>>()
    var at = 0
    while (at < bytes.size) {
        require(at + 8 <= bytes.size)
        val size = ByteBuffer.wrap(bytes, at, 4).int
        require(size >= 8 && size <= bytes.size - at)
        boxes += Triple(String(bytes, at + 4, 4, Charsets.US_ASCII), at, at + size)
        at += size
    }
    val first = boxes.indexOfFirst { it.first == "moof" }
    require(first > 0)
    val init = bytes.copyOfRange(0, boxes[first].second)
    val report = CmafBoxInspector.inspect(init)
    val encodedFragments = boxes.drop(first).chunked(2).map {
        require(it.size == 2 && it[0].first == "moof" && it[1].first == "mdat")
        bytes.copyOfRange(it[0].second, it[1].third)
    }
    val fragments = if (repetitions == 1) encodedFragments else {
        val durations = encodedFragments.map { media ->
            requireNotNull(CmafBoxInspector.inspect(media, report).fragments.single().totalDurationTicks)
        }
        var decodeTime = 0L
        List(encodedFragments.size * repetitions) { index ->
            val source = index % encodedFragments.size
            app.grandvisor.RustFeedBenchmarkFixture.retime(encodedFragments[source], index + 1, decodeTime)
                .also { decodeTime += durations[source] }
        }
    }
    val durationUs = fragments.map { media ->
        val fragment = CmafBoxInspector.inspect(media, report).fragments.single()
        require(fragment.sampleTimings.first().sampleFlags?.let { it and 0x10000L == 0L } == true)
        (requireNotNull(fragment.totalDurationTicks) * 1_000_000L / requireNotNull(fragment.timescale))
    }
    File(dir, "init.mp4").writeBytes(init)
    fragments.forEachIndexed { i, b -> File(dir, "source-$i.m4s").writeBytes(b) }
    val playlist = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n")
        append("#EXT-X-TARGETDURATION:${(durationUs.maxOrNull()!! + 999_999L) / 1_000_000L}\n")
        append("#EXT-X-MAP:URI=\"init.mp4\"\n")
        durationUs.forEachIndexed { i, us ->
            append("#EXTINF:${String.format(Locale.US, "%.6f", us / 1_000_000.0)},\nsource-$i.m4s\n")
        }
        append("#EXT-X-ENDLIST\n")
    }
    val parsed = HlsPlaylistParser().parse(Uri.fromFile(File(dir, "fixture.m3u8")),
        ByteArrayInputStream(playlist.toByteArray())) as HlsMediaPlaylist
    return ClearArchivePlaybackFixture(init, fragments, parsed)
}

/**
 * Real finite archive path from the same clear generated HEVC fixture,
 * through actual HLS parsing, CmafHttpReader, archive composition/leases,
 * Media3 DASH and an output Surface. No F1 credentials or protected pixels.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class ArchiveStartupPlaybackAndroidTest {
    @Test fun progressiveNativeCmafPresentsBeforeTailAndMatchesWholeParent() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val dir = java.nio.file.Files.createTempDirectory(instrument.targetContext.cacheDir.toPath(), "prefix-output").toFile()
        try {
            val fixture = clearArchivePlaybackFixture(dir)
            val parent = fixture.media.first()
            val track = CmafBoxInspector.inspect(fixture.init).tracks.single()
            val moof = ByteBuffer.wrap(parent).int
            val descriptor = requireNotNull(NativeProgressiveDownload.splitParentHeaders(
                fixture.init, parent.copyOfRange(0, moof + 8), parent.size, 1))
            val layout = ByteBuffer.wrap(descriptor)
            val count = layout.int
            layout.int // position of the first sample in the original parent
            assertTrue(count >= 3)
            val view = ProgressiveCmafView(parent.size, descriptor,
                { target, offset, start, length -> parent.copyInto(target, offset, start, start + length) }, {})
            val expectedFrames = 4

            fun render(uri: Uri, data: DataSource.Factory, afterFirst: () -> Unit = {}): List<Long> {
                val first = CountDownLatch(1)
                val complete = CountDownLatch(expectedFrames)
                val pictures = mutableListOf<Long>()
                val error = AtomicReference<PlaybackException?>()
                val activeDecoders = AtomicInteger()
                val peakDecoders = AtomicInteger()
                val thread = HandlerThread("GrandVisorPrefixFixture").apply { start() }
                var player: ExoPlayer? = null
                val surface = ImageReader.newInstance(requireNotNull(track.width), requireNotNull(track.height),
                    ImageFormat.YUV_420_888, 4)
                try {
                    surface.setOnImageAvailableListener({ images ->
                        while (true) {
                            val image = images.acquireNextImage() ?: break
                            image.use {
                                if (pictures.size < expectedFrames) {
                                    val luma = image.planes.first()
                                    val pixels = luma.buffer
                                    val region = image.cropRect
                                    val crc = java.util.zip.CRC32()
                                    for (y in region.top until region.bottom step 8)
                                        for (x in region.left until region.right step 8)
                                            crc.update(pixels.get(y * luma.rowStride + x * luma.pixelStride).toInt())
                                    pictures.add(crc.value)
                                    complete.countDown()
                                    first.countDown()
                                }
                            }
                        }
                    }, Handler(thread.looper))
                    instrument.runOnMainSync {
                        player = ExoPlayer.Builder(instrument.targetContext)
                            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(500, 4_000, 0, 0).build())
                            .build().apply {
                                addListener(object : Player.Listener {
                                    override fun onPlayerError(failure: PlaybackException) {
                                        error.set(failure)
                                        first.countDown()
                                    }
                                })
                                addAnalyticsListener(object : AnalyticsListener {
                                    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime,
                                        decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                                        val active = activeDecoders.incrementAndGet()
                                        peakDecoders.updateAndGet { maxOf(it, active) }
                                    }
                                    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                                        activeDecoders.decrementAndGet()
                                    }
                                })
                                setVideoSurface(surface.surface)
                                setMediaSource(ProgressiveMediaSource.Factory(data).createMediaSource(MediaItem.fromUri(uri)))
                                // This test checks exact picture content and delivery order. Leave
                                // time to acquire every picture even on a contended CI emulator.
                                setPlaybackSpeed(0.125f)
                                prepare()
                                playWhenReady = true
                            }
                    }
                    assertTrue("The decoder must output a picture while the tail is withheld", first.await(20, TimeUnit.SECONDS))
                    error.get()?.let { throw AssertionError("Fixture playback failed", it) }
                    afterFirst()
                    assertTrue("Expected initial decoded frames", complete.await(20, TimeUnit.SECONDS))
                    assertEquals(1, peakDecoders.get())
                    return pictures.toList()
                } finally {
                    instrument.runOnMainSync { player?.release() }
                    surface.setOnImageAvailableListener(null, null)
                    thread.quitSafely()
                    thread.join(3_000L)
                    surface.close()
                }
            }

            val whole = File(dir, "whole.mp4").also { file ->
                file.outputStream().use { out -> out.write(fixture.init); out.write(parent) }
            }
            val reference = render(Uri.fromFile(whole), FileDataSource.Factory())
            view.use { completeParent ->
                val prefixConsumed = java.util.concurrent.atomic.AtomicBoolean(false)
                val invalidated = java.util.concurrent.atomic.AtomicBoolean(false)
                ProgressiveCmafLocalRead(0, 1L, 0L, -1L, { true }, { invalidated.set(true) },
                    firstEarlyRead = { prefixConsumed.set(true) }).use { read ->
                    var offset = 0
                    repeat(minOf(4, count - 1)) { ordinal ->
                        val header = layout.int
                        val payload = layout.int
                        layout.position(layout.position() + header)
                        val bytes = ByteArray(header + payload)
                        completeParent.readInto(bytes, 0, offset, bytes.size)
                        assertTrue(read.offer(ordinal, HeapFragmentLease.take(bytes)))
                        offset += bytes.size
                    }
                    assertEquals(ProgressiveCmafLocalRead.PreparedTransfer.QUEUED_NATIVE_UNIT, read.preparedTransfer(2))
                    assertEquals(-1L, read.openLength(minimumUnits = 2))
                    val source = DataSource.Factory {
                        object : DataSource {
                            private var position = 0
                            private var uri: Uri? = null
                            override fun addTransferListener(transferListener: TransferListener) = Unit
                            override fun getUri(): Uri? = uri
                            override fun open(dataSpec: DataSpec): Long {
                                check(dataSpec.position == 0L)
                                uri = dataSpec.uri
                                return -1L
                            }
                            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                                val init = minOf(length, fixture.init.size - position)
                                if (init == 0) return read.read(buffer, offset, length)
                                fixture.init.copyInto(buffer, offset, position, position + init)
                                position += init
                                return init
                            }
                            override fun close() { uri = null }
                        }
                    }
                    val early = render(Uri.parse("grandvisor-fixture:///early.mp4"), source) {
                        assertTrue("Media3 consumed native units before the tail was released", prefixConsumed.get())
                        assertFalse("The full parent is still withheld",
                            read.preparedTransfer() == ProgressiveCmafLocalRead.PreparedTransfer.VALIDATED_PARENT)
                        assertTrue(read.finish(completeParent))
                    }
                    assertEquals(reference, early)
                }
                assertFalse("Expected no early-parent invalidation", invalidated.get())
                Log.i("PitwallArchiveProof", "ARCHIVE_PROGRESSIVE_DECODE_PARITY frames=$expectedFrames tailReleasedAfterFrame=true decoders=1")
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun preparedLeaseDemandSchedulesBoundedFollowingFragment() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val dir = java.nio.file.Files.createTempDirectory(instrument.targetContext.cacheDir.toPath(), "prepared-warm").toFile()
        try {
            val fixture = clearArchivePlaybackFixture(dir, repetitions = 2)
            val secondMs = (fixture.playlist.segments[1].relativeStartTimeUs + 999L) / 1000L
            fun archive() = HevcArchiveVodSession(CmafHttpReader(FileDataSource.Factory()), listOf(
                HevcArchiveVodSession.Input("fixture", fixture.playlist, null, fixture.init.copyOf(),
                    CmafBoxInspector.inspect(fixture.init), requireNotNull(fixture.playlist.segments.first().initializationSegment))
            ), "fixture").apply { configureNativeBudget(instrument.targetContext) }
            archive().use { session ->
                session.prepare(0L)
                session.prepareHandoffAt(0L, retainForDecoder = true)
                assertFalse("preflight alone must not fetch a following group", session.hasPreparedSeek(secondMs))
                val source = session.dataSourceFactory().createDataSource()
                try {
                    source.open(androidx.media3.datasource.DataSpec.Builder()
                        .setUri(Uri.parse("grandvisor-archive:///s-0.m4s")).build())
                    val deadline = SystemClock.elapsedRealtime() + 10_000L
                    while (!session.hasPreparedSeek(secondMs) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
                    assertTrue("actual prepared media demand starts bounded warmup", session.hasPreparedSeek(secondMs))
                } finally { source.close() }
            }
            archive().use { session ->
                session.prepare(0L)
                session.prepareHandoffAt(0L, retainForDecoder = true)
                session.updateThermalStatus(3)
                val source = session.dataSourceFactory().createDataSource()
                try {
                    source.open(androidx.media3.datasource.DataSpec.Builder()
                        .setUri(Uri.parse("grandvisor-archive:///s-0.m4s")).build())
                    Thread.sleep(250)
                    assertFalse("thermal admission suppresses optional work", session.hasPreparedSeek(secondMs))
                } finally { source.close() }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun matchedActualArchiveHandoffRetainsOnlyOneDecoderAndMeasuresFirstFrame() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val dir = java.nio.file.Files.createTempDirectory(instrument.targetContext.cacheDir.toPath(), "archive-handoff").toFile()
        val samples = mutableListOf<Pair<Boolean, Long>>()
        try {
            val fixture = clearArchivePlaybackFixture(dir)
            fun session() = HevcArchiveVodSession(CmafHttpReader(FileDataSource.Factory()), listOf(
                HevcArchiveVodSession.Input("fixture", fixture.playlist, null, fixture.init.copyOf(),
                    CmafBoxInspector.inspect(fixture.init), requireNotNull(fixture.playlist.segments.first().initializationSegment))
            ), "fixture")
            // Alternate matched conditions to avoid always warming the same candidate last.
            for (retain in listOf(false, true, true, false)) {
                session().use { archive ->
                    val startup = ArchiveCompositionStartup(stage = { stage, elapsed ->
                        Log.i("PitwallArchiveProof", "ARCHIVE_MATCHED_STAGE retain=$retain stage=$stage elapsedMs=$elapsed")
                    })
                    var host: ExoPlayer? = null
                    var sink: ImageReader? = null
                    val drain = HandlerThread("PitwallArchiveMatched").apply { start() }
                    val decoded = CountDownLatch(1)
                    val error = AtomicReference<String?>(null)
                    val active = AtomicInteger()
                    val peak = AtomicInteger()
                    val initializations = AtomicInteger()
                    val releasedAt = AtomicLong()
                    val frameAt = AtomicLong()
                    try {
                        runBlocking {
                            startup.start(preflight = {
                                archive.prepare(0L)
                                archive.prepareHandoffAt(0L, retainForDecoder = retain)
                                archive
                            }, releaseSources = {
                                releasedAt.set(SystemClock.elapsedRealtime())
                            }, replaceHost = { prepared ->
                                instrument.runOnMainSync {
                                    val reader = ImageReader.newInstance(prepared.width, prepared.height,
                                        ImageFormat.YUV_420_888, 3)
                                    sink = reader
                                    reader.setOnImageAvailableListener({ available ->
                                        while (true) {
                                            val image = available.acquireNextImage() ?: break
                                            image.close()
                                            if (frameAt.compareAndSet(0L, SystemClock.elapsedRealtime())) decoded.countDown()
                                        }
                                    }, Handler(drain.looper))
                                    val player = ExoPlayer.Builder(instrument.targetContext).build()
                                    host = player
                                    player.addListener(object : Player.Listener {
                                        override fun onPlayerError(failure: PlaybackException) {
                                            error.set(failure.errorCodeName)
                                            decoded.countDown()
                                        }
                                    })
                                    player.addAnalyticsListener(object : AnalyticsListener {
                                        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime,
                                            decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                                            initializations.incrementAndGet()
                                            val count = active.incrementAndGet()
                                            peak.updateAndGet { maxOf(it, count) }
                                        }
                                        override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                                            active.decrementAndGet()
                                        }
                                    })
                                    player.setVideoSurface(reader.surface)
                                    player.setMediaSource(DashMediaSource.Factory(prepared.dataSourceFactory())
                                        .createMediaSource(MediaItem.fromUri(HevcArchiveVodSession.MANIFEST_URI)))
                                    player.prepare()
                                    player.playWhenReady = true
                                }
                                assertTrue("Archive never produced a real frame", decoded.await(30, TimeUnit.SECONDS))
                                error.get()?.let { throw AssertionError(it) }
                                assertTrue(frameAt.get() >= releasedAt.get())
                                prepared.finishPreparedHandoff()
                            }, restoreSources = { instrument.runOnMainSync { host?.release(); host = null } },
                                dispose = { it.finishPreparedHandoff() })
                        }
                        assertEquals(1, initializations.get())
                        assertEquals(1, peak.get())
                        val blankMs = frameAt.get() - releasedAt.get()
                        samples += retain to blankMs
                        Log.i("PitwallArchiveProof", "ARCHIVE_MATCHED_FIRST_FRAME retain=$retain blankMs=$blankMs decoderInitializations=${initializations.get()} peakDecoders=${peak.get()}")
                    } finally {
                        instrument.runOnMainSync { host?.release(); sink?.setOnImageAvailableListener(null, null) }
                        drain.quitSafely(); drain.join(5000L); sink?.close()
                    }
                }
            }
            assertEquals(2, samples.count { it.first })
            assertEquals(2, samples.count { !it.first })
            // Raw matched timings, not a claimed speedup on unqualified devices.
            Log.i("PitwallArchiveProof", "ARCHIVE_MATCHED_SUMMARY cold=${samples.filterNot { it.first }.map { it.second }} retained=${samples.filter { it.first }.map { it.second }}")

            // Supersession occurs after real archive preparation, before any decoder ownership.
            session().use { archive ->
                val startup = ArchiveCompositionStartup()
                try {
                    runBlocking {
                        startup.start(preflight = { archive.prepare(0L); archive.prepareHandoffAt(0L, true); archive },
                            releaseSources = { fail("Obsolete real archive touched decoder") },
                            replaceHost = { fail("Obsolete real archive installed a host") },
                            restoreSources = { fail("Untouched source was rolled back") },
                            dispose = { it.finishPreparedHandoff() },
                            validatePrepared = { throw CancellationException("fixture superseded") })
                    }
                    fail("Expected supersession")
                } catch (_: CancellationException) {}
                assertFalse(startup.sourceDecodersTouched)
                assertFalse(startup.hostReplaced)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun visibleFallbackHandoffAndCancellationRestoreRealMedia3Decoder() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val dir = java.nio.file.Files.createTempDirectory(instrument.targetContext.cacheDir.toPath(), "archive-fallback").toFile()
        val activity = instrument.startActivitySync(android.content.Intent(instrument.targetContext,
            app.grandvisor.scene.SingleDecoderSceneTestActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as app.grandvisor.scene.SingleDecoderSceneTestActivity
        val surfaceReady = CountDownLatch(1)
        val surfaceView = AtomicReference<android.view.SurfaceView>()
        val firstAt = AtomicLong()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        var fallback: HevcComposedPlayback? = null
        var replacement: ExoPlayer? = null
        var first = CountDownLatch(1)
        val fault = AtomicReference<String?>(null)
        var releaseEvent = CountDownLatch(1)
        var oldReleased = false
        val firstFramePosition = AtomicLong(-1L)
        var resumedAt = -1L
        try {
            instrument.runOnMainSync {
                val view = android.view.SurfaceView(activity)
                surfaceView.set(view)
                view.holder.addCallback(object : android.view.SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: android.view.SurfaceHolder) { surfaceReady.countDown() }
                    override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {}
                })
                activity.root.addView(view, android.widget.FrameLayout.LayoutParams(320,180))
            }
            assertTrue("Real visible fallback SurfaceView not created",surfaceReady.await(10,TimeUnit.SECONDS))
            // The two-second source would wrap during the real SurfaceView check.
            // Use a longer, monotonic fixture so returning to zero cannot pass the clock test.
            val data = clearArchivePlaybackFixture(dir, repetitions = 12)
            fun createArchive() = HevcArchiveVodSession(CmafHttpReader(FileDataSource.Factory()), listOf(
                HevcArchiveVodSession.Input("fixture", data.playlist, null, data.init.copyOf(),
                    CmafBoxInspector.inspect(data.init), requireNotNull(data.playlist.segments.first().initializationSegment))
            ), "fixture")
            fun watch(player: ExoPlayer) {
                player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        fault.set(error.errorCodeName); first.countDown()
                    }
                    override fun onRenderedFirstFrame() {
                        if (firstAt.compareAndSet(0L,SystemClock.elapsedRealtime())) firstFramePosition.set(player.currentPosition)
                        first.countDown()
                    }
                })
                player.addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                        initializedTimestampMs: Long, initializationDurationMs: Long) {
                        val count = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it,count) }
                    }
                    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                        active.decrementAndGet(); releaseEvent.countDown()
                    }
                })
            }
            fun waitFrame() {
                assertTrue("Actual first frame not rendered", first.await(30, TimeUnit.SECONDS))
                fault.get()?.let { throw AssertionError(it) }
                // A decoder callback alone is not evidence of visible output.
                // Read only this synthetic clear fixture, never a protected path.
                val until = SystemClock.elapsedRealtime() + 5000L
                var visible = false
                do {
                    val bitmap = android.graphics.Bitmap.createBitmap(320,180,android.graphics.Bitmap.Config.ARGB_8888)
                    val copied = CountDownLatch(1)
                    val result = AtomicInteger(-1)
                    try {
                        instrument.runOnMainSync {
                            android.view.PixelCopy.request(checkNotNull(surfaceView.get()),bitmap,
                                { code -> result.set(code); copied.countDown() },Handler(android.os.Looper.getMainLooper()))
                        }
                        assertTrue("Visible fallback PixelCopy timed out",copied.await(5,TimeUnit.SECONDS))
                        if (result.get() == android.view.PixelCopy.SUCCESS) {
                            visible = (1..7).any { x -> (1..4).any { y ->
                                val pixel = bitmap.getPixel(x*40,y*36)
                                android.graphics.Color.red(pixel) + android.graphics.Color.green(pixel) +
                                    android.graphics.Color.blue(pixel) > 60
                            } }
                        }
                    } finally { bitmap.recycle() }
                    if (!visible) SystemClock.sleep(50)
                } while (!visible && SystemClock.elapsedRealtime() < until)
                assertTrue("Actual SurfaceView picture must contain visible clear pixels",visible)
            }
            fun startFallback(position: Long) {
                first = CountDownLatch(1)
                firstAt.set(0L)
                firstFramePosition.set(-1L)
                releaseEvent = CountDownLatch(1)
                instrument.runOnMainSync {
                    val owner = HevcComposedPlayback(instrument.targetContext, data.init, data.media)
                    fallback = owner
                    watch(owner.player)
                    owner.setVideoSurface(checkNotNull(surfaceView.get()).holder.surface)
                    owner.player.repeatMode = Player.REPEAT_MODE_OFF
                    owner.player.seekTo(position)
                    owner.prepare()
                }
            }
            fun releaseFallback() {
                instrument.runOnMainSync { checkNotNull(fallback).player.stop() }
                assertTrue("Old MediaCodec release callback missing", releaseEvent.await(10, TimeUnit.SECONDS))
                assertEquals(0,active.get())
                instrument.runOnMainSync { fallback?.release(); fallback = null }
                oldReleased = true
            }
            fun startReplacement(archive: HevcArchiveVodSession, target: Long) {
                first = CountDownLatch(1)
                firstAt.set(0L)
                firstFramePosition.set(-1L)
                releaseEvent = CountDownLatch(1)
                instrument.runOnMainSync {
                    val player = ExoPlayer.Builder(instrument.targetContext).build()
                    replacement = player
                    watch(player)
                    player.setVideoSurface(checkNotNull(surfaceView.get()).holder.surface)
                    player.setMediaSource(DashMediaSource.Factory(archive.dataSourceFactory())
                        .createMediaSource(MediaItem.fromUri(HevcArchiveVodSession.MANIFEST_URI)))
                    player.seekTo(target)
                    player.prepare(); player.playWhenReady = true
                }
            }
            fun releaseReplacement() {
                if (replacement == null) return
                instrument.runOnMainSync { checkNotNull(replacement).stop() }
                assertTrue("Replacement decoder did not retire", releaseEvent.await(10, TimeUnit.SECONDS))
                assertEquals(0,active.get())
                instrument.runOnMainSync { replacement?.release(); replacement = null }
            }
            // Exercise success, cancellation before old decoder release,
            // cancellation after release, and failure after new host installation.
            for (scenario in listOf("SUCCESS","PREFLIGHT_CANCEL","RELEASE_CANCEL","HOST_FAILURE")) {
                oldReleased = false
                startFallback(4_000L); waitFrame()
                assertEquals(1,active.get())
                var target = 0L
                var releasedAt = 0L
                val stages = mutableListOf<String>()
                createArchive().use { archive ->
                    val startup = ArchiveCompositionStartup(stage = { stage,_ -> stages += stage })
                    val outcome = runCatching {
                        runBlocking {
                            startup.start(preflight = {
                                archive.prepare(0L)
                                // Sample the actually rendered fallback after preflight.
                                instrument.runOnMainSync {
                                    target = checkNotNull(fallback).player.currentPosition
                                        .coerceIn(0L, (archive.durationUs / 1000L - 100L).coerceAtLeast(0L))
                                    checkNotNull(fallback).pause()
                                }
                                archive.prepareHandoffAt(target, true)
                                assertEquals("Preflight must retain the old decoder",1,active.get())
                                archive
                            }, releaseSources = {
                                releasedAt = SystemClock.elapsedRealtime()
                                releaseFallback()
                            }, replaceHost = {
                                assertTrue(oldReleased)
                                startReplacement(it,target); waitFrame()
                                if (scenario == "HOST_FAILURE") throw java.io.IOException("offline replacement failed after real first frame")
                                it.finishPreparedHandoff()
                            }, restoreSources = { replaced ->
                                assertEquals(scenario == "HOST_FAILURE",replaced)
                                releaseReplacement()
                                startFallback(target)
                                // Wait outside Main for actual restored output.
                                waitFrame()
                                // PixelCopy can take seconds on a software emulator. Compare
                                // the clock at the actual first-frame callback rather than a later lap.
                                resumedAt = firstFramePosition.get()
                            }, dispose = { it.finishPreparedHandoff() },
                                validatePrepared = {
                                    if (scenario == "PREFLIGHT_CANCEL" ||
                                        scenario == "RELEASE_CANCEL" && oldReleased)
                                        throw CancellationException("offline supersession")
                                })
                        }
                    }
                    when (scenario) {
                        "SUCCESS" -> {
                            outcome.getOrThrow()
                            assertTrue(startup.hostReplaced)
                            Log.i("PitwallArchiveProof","ARCHIVE_VISIBLE_HANDOFF targetMs=$target blankMs=${firstAt.get()-releasedAt} peakDecoders=${peak.get()}")
                            releaseReplacement()
                        }
                        "PREFLIGHT_CANCEL" -> {
                            assertTrue(outcome.exceptionOrNull() is CancellationException)
                            assertFalse(startup.sourceDecodersTouched)
                            assertEquals(1,active.get())
                            // The coordinator did not release the fallback;
                            // explicitly unfreeze the test's sampled playhead.
                            instrument.runOnMainSync { checkNotNull(fallback).play() }
                            releaseFallback()
                        }
                        else -> {
                            assertTrue(outcome.isFailure)
                            assertTrue(startup.sourceDecodersTouched)
                            assertEquals(1,active.get())
                            assertTrue("Restored first frame at $resumedAt ms, expected $target ms in $scenario",
                                resumedAt >= 0L && kotlin.math.abs(resumedAt-target) <= 1500L)
                            releaseFallback()
                        }
                    }
                    assertEquals(0,active.get())
                    assertTrue("No concurrent video decoders in $scenario",peak.get() <= 1)
                    Log.i("PitwallArchiveProof","ARCHIVE_VISIBLE_ROLLBACK scenario=$scenario stages=$stages peakDecoders=${peak.get()}")
                }
            }
        } finally {
            instrument.runOnMainSync {
                replacement?.release(); fallback?.release()
                activity.finish()
            }
            assertTrue("Archive proof Activity did not retire",activity.awaitDestroyed())
            instrument.waitForIdleSync()
            dir.deleteRecursively()
        }
    }


    /**
     * Installs real offline route owners at the existing AppState coordinator
     * boundary. No protected samples, licensed media, or remote decoder are
     * needed to exercise sender ownership and terminal retirement.
     */
    @Test fun appScreenOffAndStopRetireArchiveNativeAndBakedOwnersEvenOnProducerFailure() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "cast-cross-route").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
        val address = java.net.InetAddress.getByName("127.0.0.1")
        val aliasA = "pitwall_tls_test_route_a_" + java.util.UUID.randomUUID().toString().replace("-", "")
        val aliasB = "pitwall_tls_test_route_b_" + java.util.UUID.randomUUID().toString().replace("-", "")
        var stateUnderTest: app.grandvisor.AppState? = null
        var feed: app.grandvisor.FeedPlayer? = null
        var archive: HevcArchiveVodSession? = null
        var relay: app.grandvisor.cast.SceneCastRelay? = null
        var native: app.grandvisor.cast.NativeComposedCastSession? = null
        var rejected: app.grandvisor.cast.NativeComposedCastSession? = null
        var baked: app.grandvisor.cast.BakedCastLiveSession? = null
        val producerCloses = AtomicInteger()
        val unexpectedFailure = AtomicReference<String?>(null)
        fun <T> main(action: () -> T): T {
            val result = AtomicReference<T>()
            instrument.runOnMainSync { result.set(action()) }
            return result.get()
        }
        fun until(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 15000L
            while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
            assertTrue(label,condition())
        }
        fun listening(url: String): Boolean {
            val port = java.net.URI(url).port
            return runCatching {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(address,port),1000) }
            }.isSuccess
        }
        try {
            val data = clearArchivePlaybackFixture(dir)
            val factory = FileDataSource.Factory()
            val reader = CmafHttpReader(factory)
            val session = HevcArchiveVodSession(reader,listOf(
                HevcArchiveVodSession.Input("fixture",data.playlist,null,data.init.copyOf(),
                    CmafBoxInspector.inspect(data.init),requireNotNull(data.playlist.segments.first().initializationSegment))
            ),"fixture")
            archive = session
            session.prepare(0L)
            val archiveRoute = app.grandvisor.cast.SceneCastRelay(session,reader,"127.0.0.1",address)
            relay = archiveRoute
            // Session base releases independently; the actual relay owns a lease.
            session.close()
            val localIdentity = app.grandvisor.cast.local.PitwallTls.identityForAlias(aliasA)
            val peerIdentity = app.grandvisor.cast.local.PitwallTls.identityForAlias(aliasB)
            val tls = app.grandvisor.cast.local.PitwallTls.Session(localIdentity,peerIdentity.certificate,"000000","TLSv1.2")
            fun nativeRelay() = app.grandvisor.cast.NativeComposedCastSession(
                listOf(F1DashFeedCapture.Feed("fixture",Uri.fromFile(File(dir,"fixture.mpd")).toString()),
                    F1DashFeedCapture.Feed("second",Uri.fromFile(File(dir,"second.mpd")).toString())),
                999999992L, "PitwallOfflineProof","offline-fixture-ascendon","offline-fixture-entitlement",factory,"127.0.0.1",address,720,"en",false,
                session.durationUs / 1000L,0L,0L,"fixture",tls=tls,nativeContext=context)
            val nativeRoute = nativeRelay()
            native = nativeRoute
            val rejectedRoute = nativeRelay()
            rejected = rejectedRoute
            val bakedRoute = app.grandvisor.cast.BakedCastLiveSession("127.0.0.1",address,reader,
                Uri.fromFile(File(dir,"unused-audio.m3u8")),"fixture",1,scope,onFailure={unexpectedFailure.set(it)})
            baked = bakedRoute
            val coordinator = main {
                val owner = app.grandvisor.FeedPlayer(context,app.grandvisor.PlayInfo("https://offline.invalid/hud.mpd",null,"DASH"),
                    "","","PitwallOfflineProof",false,false,"en",startWithVideo=false,offlineHudProof=true)
                feed = owner
                val state = app.grandvisor.AppState(context,scope,"PitwallOfflineProof","0") {}
                stateUnderTest = state
                state.installOfflineCastProof(app.grandvisor.Tile(992,999999992L,app.grandvisor.Channel("Offline",1),owner))
            }
            val direct = app.grandvisor.cast.DirectCastRoute(992, 999999992L, 1, "fixture")
            main {
                val incumbent = app.grandvisor.cast.LocalCastMedia.Direct(direct)
                coordinator.direct = direct
                assertEquals(incumbent, coordinator.localMedia())
                // The sender has requested a multifeed relay, and the TV
                // rejected it without touching the already authorized channel.
                coordinator.direct = null
                coordinator.native = rejectedRoute
                assertFalse(coordinator.restoreLocalMedia(incumbent, app.grandvisor.cast.LocalCastMedia.Native(nativeRoute)))
                assertSame(rejectedRoute, coordinator.native)
                assertTrue(coordinator.restoreLocalMedia(incumbent, app.grandvisor.cast.LocalCastMedia.Native(rejectedRoute)))
                assertSame(direct, coordinator.direct)
                assertNull(coordinator.native)
            }
            until("Rejected native relay retired without closing the direct route") { rejectedRoute.retirementVerified() }
            assertFalse(listening(rejectedRoute.mediaUrl))
            main {
                coordinator.direct = null
                coordinator.ensureReplacementCapacity()
                coordinator.archive = archiveRoute
                checkNotNull(stateUnderTest).pauseForBackground()
                assertTrue(checkNotNull(stateUnderTest).retainForCast())
                assertFalse(archiveRoute.retirementVerified())
            }
            assertTrue(listening(archiveRoute.googleCastMediaUrl))
            // Keep an admitted real reader blocked in the HTTP header parser.
            java.net.Socket(address,java.net.URI(archiveRoute.googleCastMediaUrl).port).use { oldReader ->
                oldReader.soTimeout = 5000
                oldReader.getOutputStream().apply { write("GET ".toByteArray());flush() }
                // A TCP connect alone does not prove that accept() has admitted
                // the connection. Exercise the exact reader owned by the relay.
                until("Exact archive reader admitted"){archiveRoute.hasAdmittedSocket(oldReader.localPort)}
                main {
                    coordinator.retireArchive()
                    coordinator.native = nativeRoute
                    assertTrue(coordinator.hasRetiredMedia)
                    assertFalse(coordinator.restoreLocalMedia(app.grandvisor.cast.LocalCastMedia.Direct(direct),
                        app.grandvisor.cast.LocalCastMedia.Native(nativeRoute)))
                    assertThrows(IllegalStateException::class.java) { coordinator.ensureReplacementCapacity() }
                    checkNotNull(stateUnderTest).pauseForBackground()
                    assertTrue(checkNotNull(stateUnderTest).retainForCast())
                    // A replacement request is not a receiver acknowledgement.
                    assertFalse(archiveRoute.retirementVerified())
                }
                assertTrue(listening(archiveRoute.googleCastMediaUrl))
                main { coordinator.confirmRendering() }
                until("Old archive reader and lease retired") { archiveRoute.retirementVerified() }
                assertFalse(listening(archiveRoute.googleCastMediaUrl))
                val closed = try { oldReader.getInputStream().read() == -1 }
                    catch (_: java.net.SocketException) { true }
                assertTrue("Retired archive socket not closed",closed)
            }
            val rejectedReplacement = nativeRelay()
            rejected = rejectedReplacement
            val incumbentPump = kotlinx.coroutines.Job(scope.coroutineContext[kotlinx.coroutines.Job])
            val rejectedPump = kotlinx.coroutines.Job(scope.coroutineContext[kotlinx.coroutines.Job])
            main {
                coordinator.ensureReplacementCapacity()
                coordinator.nativePump = incumbentPump
                coordinator.retireNative(keepPublishing = nativeRoute)
                coordinator.native = rejectedReplacement
                coordinator.nativePump = rejectedPump
                assertTrue(incumbentPump.isActive)
                assertEquals(app.grandvisor.cast.LocalCastMedia.Native(rejectedReplacement), coordinator.localMedia())
                assertTrue(coordinator.restoreLocalMedia(app.grandvisor.cast.LocalCastMedia.Native(nativeRoute),
                    app.grandvisor.cast.LocalCastMedia.Native(rejectedReplacement)))
                assertSame(incumbentPump, coordinator.nativePump)
                assertTrue(incumbentPump.isActive)
                assertTrue(rejectedPump.isCancelled)
            }
            until("The replacement retired and left the incumbent producer in place") {
                rejectedReplacement.retirementVerified()
            }
            main {
                coordinator.ensureReplacementCapacity()
                assertTrue(nativeRoute.compositionGroup in coordinator.retainedCompositionGroups())
                assertTrue(checkNotNull(stateUnderTest).castingActive)
                checkNotNull(stateUnderTest).pauseForBackground()
                assertFalse(nativeRoute.retirementVerified())
                coordinator.retireNative()
                assertTrue(incumbentPump.isCancelled)
                coordinator.baked = bakedRoute
                coordinator.installBakedProducer(bakedRoute,AutoCloseable {
                    producerCloses.incrementAndGet()
                    // Simulate an uncertain producer-close result: the real
                    // relay/publisher/audio/native owners must still retire.
                    throw IllegalStateException("offline producer close acknowledgement lost")
                })
                assertTrue(checkNotNull(stateUnderTest).castControllerOnly)
                checkNotNull(stateUnderTest).pauseForBackground()
                assertTrue(bakedRoute.acceptingCapture())
                assertTrue(coordinator.hasRetiredMedia)
                assertTrue(nativeRoute.compositionGroup in coordinator.retainedCompositionGroups())
            }
            assertTrue(listening(nativeRoute.mediaUrl))
            assertTrue(listening(bakedRoute.url))
            // Explicit stop during unconfirmed native -> baked replacement.
            main { checkNotNull(stateUnderTest).stopFullSceneCast() }
            until("Actual native capture and TLS relay retired") { nativeRoute.retirementVerified() }
            until("Actual baked audio, publisher and relay retired") { bakedRoute.mediaRetirementVerified() }
            assertTrue(bakedRoute.graphicsRetirementVerified())
            assertFalse(listening(nativeRoute.mediaUrl))
            assertFalse(listening(bakedRoute.url))
            assertEquals(1,producerCloses.get())
            assertNull(unexpectedFailure.get())
            main {
                assertFalse(coordinator.active)
                assertFalse(checkNotNull(stateUnderTest).retainForCast())
                assertFalse(bakedRoute.acceptingCapture())
                assertFalse(nativeRoute.compositionGroup in coordinator.retainedCompositionGroups())
                // An injected producer failure remains fail-closed even
                // though the independent media owners actually retired.
                assertTrue(coordinator.hasRetiredMedia)
                assertThrows(IllegalStateException::class.java) { coordinator.ensureReplacementCapacity() }
                checkNotNull(stateUnderTest).stopFullSceneCast()
                assertEquals(1,producerCloses.get())
            }
        } finally {
            main {
                stateUnderTest?.close()
                stateUnderTest?.tiles?.clear()
                feed?.release()
            }
            runCatching { relay?.close() }
            runCatching { native?.close() }
            runCatching { rejected?.close() }
            runCatching { baked?.close() }
            runCatching { archive?.close() }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            runCatching {
                java.security.KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null);deleteEntry(aliasA);deleteEntry(aliasB)
                }
            }
            dir.deleteRecursively()
        }
    }

}
