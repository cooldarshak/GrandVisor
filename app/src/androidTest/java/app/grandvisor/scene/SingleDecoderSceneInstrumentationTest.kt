package app.grandvisor.scene

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodecList
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.widget.FrameLayout
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.tiled.HevcComposedPlayback
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real GPU pixels after layout changes, using the same clear synthetic asset as the codec proof. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SingleDecoderSceneInstrumentationTest {
    @Test fun movesAndOverlapsCameraPixelsWithoutStartingAnotherVideoDecoder() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bytes = instrumentation.context.assets.open("hevc_tizen_cmaf_grid.mp4").use { it.readBytes() }
        val firstMoof = boxes(bytes).first { it.first == "moof" }.second
        val fragments = mutableListOf<ByteArray>()
        val media = boxes(bytes).filter { it.second >= firstMoof }
        for (pair in media.chunked(2)) {
            require(pair.size == 2 && pair[0].first == "moof" && pair[1].first == "mdat")
            fragments += bytes.copyOfRange(pair[0].second, pair[1].third)
        }
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        var playback: HevcComposedPlayback? = null
        var view: SingleDecoderSceneView? = null
        val failure = AtomicReference<String?>(null)
        val decoder = AtomicReference<String?>(null)
        val initializations = AtomicInteger()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val firstFrame = CountDownLatch(1)
        val recoverySeek = CountDownLatch(1)
        val submitted = AtomicReference<VideoScene?>()
        fun scene(windows: List<VideoWindow>) = VideoScene(800f, 600f,
            playback!!.outputWidth, playback!!.outputHeight, 2, windows)
        val a = VideoWindow(10, 0, 0f, 0f, 400f, 225f, 0f)
        val b = VideoWindow(11, 1, 400f, 300f, 400f, 225f, 1f)
        fun captureUntil(predicate: (Bitmap) -> Boolean): Bitmap {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            do {
                failure.get()?.let { throw AssertionError(it) }
                var image: Bitmap? = null
                instrumentation.runOnMainSync { if (view!!.isAvailable) image = view!!.getBitmap(800, 600) }
                image?.let { if (predicate(it)) return it else it.recycle() }
                SystemClock.sleep(40)
            } while (SystemClock.elapsedRealtime() < deadline)
            throw AssertionError("Scene pixels did not reach the requested layout")
        }
        try {
            instrumentation.runOnMainSync {
                playback = HevcComposedPlayback(activity, bytes.copyOfRange(0, firstMoof), fragments)
                playback!!.player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { failure.set(error.errorCodeName); firstFrame.countDown() }
                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo, reason: Int) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) recoverySeek.countDown()
                    }
                })
                playback!!.player.addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, name: String,
                        initializedTimestampMs: Long, initializationDurationMs: Long) {
                        decoder.set(name); initializations.incrementAndGet()
                        val count = active.incrementAndGet(); maxActive.updateAndGet { maxOf(it, count) }
                    }
                    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, name: String) { active.decrementAndGet() }
                    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                        // Media3 reports this for EVERY new output surface. Never pause
                        // recovery playback from this callback.
                        firstFrame.countDown()
                    }
                })
                view = SingleDecoderSceneView(activity).apply {
                    onFailure = { failure.set(it); firstFrame.countDown() }
                    onSceneSubmitted = { submitted.set(it) }
                }
                activity.root.addView(view, FrameLayout.LayoutParams(-1, -1))
                view!!.bind(playback!!.player, scene(listOf(a, b)))
                // Render the first picture while paused for deterministic layout pixels.
                playback!!.prepare(playWhenReady = false)
            }
            assertTrue("No first frame from the scene decoder", firstFrame.await(30, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError(it) }
            // Allow any frame already queued when pause reached the codec to settle before comparing.
            instrumentation.waitForIdleSync()
            SystemClock.sleep(250)
            val original = captureUntil { image ->
                patchBrightness(image, 0, 0) > 30 && patchBrightness(image, 400, 300) > 30 &&
                    Color.red(image.getPixel(600, 100)) < 5
            }
            try {
                assertTrue("The two atlas cameras must show different source pixels", patchDifference(original, 0, 0, original, 400, 300) > 15)
                // Select a third camera before its atlas is ready. Both installed
                // cameras must still occupy their original slots, with distinct pixels.
                instrumentation.runOnMainSync {
                    val installed = scene(listOf(a, b))
                    val requested = scene(listOf(a.copy(width = 200f), b.copy(x = 0f)))
                    view!!.bind(playback!!.player,
                        requested.duringSelection(installed, selectionMatches = false, inPip = false))
                }
                captureUntil { held -> patchDifference(original, 0, 0, held, 0, 0) < 6 &&
                    patchDifference(original, 400, 300, held, 400, 300) < 6 &&
                    patchDifference(held, 0, 0, held, 400, 300) > 15 }.recycle()
                instrumentation.runOnMainSync {
                    view!!.bind(playback!!.player, scene(listOf(a.copy(x = 400f, y = 300f), b.copy(x = 0f, y = 0f))))
                }
                captureUntil { moved -> patchDifference(original, 0, 0, moved, 400, 300) < 6 &&
                    patchDifference(original, 400, 300, moved, 0, 0) < 6 }.recycle()
                // Restore the original destination geometry before swapping source
                // indices. Otherwise the moved and reordered frames have identical
                // pixels and a stale buffer can satisfy the pixel predicate.
                val originalScene = scene(listOf(a, b))
                instrumentation.runOnMainSync {
                    view!!.bind(playback!!.player, originalScene)
                }
                captureUntil { restored -> patchDifference(original, 0, 0, restored, 0, 0) < 6 &&
                    patchDifference(original, 400, 300, restored, 400, 300) < 6 &&
                    submitted.get() == originalScene }.recycle()
                // Keep destination IDs and geometry fixed while reassigning
                // encoded source indices. Require both marked pixels and the
                // renderer's post-swap submission, not merely request timing.
                val sourceReordered = scene(listOf(a.copy(source=1),b.copy(source=0)))
                instrumentation.runOnMainSync {
                    view!!.bind(playback!!.player, sourceReordered)
                }
                captureUntil { reordered -> patchDifference(original, 0, 0, reordered, 400, 300) < 6 &&
                    patchDifference(original, 400, 300, reordered, 0, 0) < 6 &&
                    submitted.get() == sourceReordered }.recycle()
                instrumentation.waitForIdleSync()
                assertEquals("Submitted layout must match the marked source pixels, not request timing",sourceReordered,submitted.get())
                instrumentation.runOnMainSync {
                    view!!.bind(playback!!.player, scene(listOf(a, b.copy(x = 0f, y = 0f, z = 9f))))
                }
                captureUntil { overlap -> patchDifference(original, 400, 300, overlap, 0, 0) < 6 &&
                    patchBrightness(overlap, 400, 300) < 5 }.recycle()
                assertEquals("Moving windows must reuse the initialized video decoder", 1, initializations.get())
                assertEquals("The renderer must not create parallel video decoders", 1, maxActive.get())
                val codec = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == decoder.get() }
                assertNotNull("No observed scene decoder", codec)
                // Hosted Android emulators normally expose only Google's
                // software HEVC codec. They still run a *real* MediaCodec,
                // SurfaceTexture and GLES path for pixel/lifetime validation,
                // but cannot certify hardware decoder selection. Never permit
                // a physical phone/TV to satisfy this synthetic-only exception.
                val isEmulator = Build.FINGERPRINT.startsWith("generic", ignoreCase = true) ||
                    Build.HARDWARE.equals("ranchu", ignoreCase = true) ||
                    Build.HARDWARE.equals("goldfish", ignoreCase = true) ||
                    Build.MODEL.startsWith("sdk_gphone", ignoreCase = true)
                val offersHardwareHevc = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.any {
                    !it.isEncoder && it.isHardwareAccelerated &&
                        it.supportedTypes.any { mime -> mime.equals("video/hevc", ignoreCase = true) }
                }
                assertTrue(
                    "Software HEVC is acceptable ONLY on an emulator with no advertised hardware HEVC; " +
                        "physical playback MUST use the selected hardware decoder",
                    codec!!.isHardwareAccelerated || (isEmulator && !offersHardwareHevc)
                )
                Log.i("GrandVisorSingleDecoder",
                    "SCENE_CODEC_HARDWARE_ACCEPTANCE observed=${codec.name} hardware=${codec.isHardwareAccelerated} " +
                        "emulator=$isEmulator hardwareHevcAvailable=$offersHardwareHevc " +
                        "physicalHardwareGate=${if (isEmulator) "NOT_MEASURED" else "TESTED"}")
                // Recreate the REAL TextureView output, then seek while the same
                // one-player HEVC archive remains active. This exercises the
                // TextureView/EGL lifecycle rather than only crop geometry.
                val recoveredFrame = CountDownLatch(1)
                val replacementCorrelation = SceneCodecTimestampCorrelation()
                instrumentation.runOnMainSync {
                    view!!.release()
                    activity.root.removeView(view)
                    view = SingleDecoderSceneView(activity).apply {
                        onFirstFrame = { recoveredFrame.countDown() }
                        onFailure = { failure.set(it); recoveredFrame.countDown() }
                    }
                    activity.root.addView(view, FrameLayout.LayoutParams(-1, -1))
                    view!!.bind(playback!!.player, scene(listOf(a, b)), correlation = replacementCorrelation)
                }
                // EGL creates and attaches the codec surface asynchronously. Seeking and
                // playing the short fixture before attachment races its entire timeline.
                // The correlation becomes active only after Media3 owns the new surface.
                val attachDeadline = SystemClock.elapsedRealtime() + 30_000L
                while (!replacementCorrelation.active && SystemClock.elapsedRealtime() < attachDeadline) {
                    failure.get()?.let { throw AssertionError(it) }
                    SystemClock.sleep(20)
                }
                failure.get()?.let { throw AssertionError(it) }
                assertTrue("Replacement TextureView did not attach a decoder surface", replacementCorrelation.active)
                instrumentation.runOnMainSync {
                    playback!!.player.seekTo(0L)
                    playback!!.player.play()
                }
                assertTrue("Recovery seek was not delivered", recoverySeek.await(10, TimeUnit.SECONDS))
                assertTrue("A real clear TextureView must recover after seek and output recreation",
                    recoveredFrame.await(30, TimeUnit.SECONDS))
                failure.get()?.let { throw AssertionError(it) }
                captureUntil { image ->
                    patchBrightness(image, 0, 0) > 30 &&
                        patchBrightness(image, 400, 300) > 30 &&
                        motionDifference(original, image, 0, 0) > 1.0 &&
                        motionDifference(original, image, 400, 300) > 1.0
                }.recycle()
                // The pixel check above witnesses changed content from both
                // cameras; player position alone cannot prove moving output.
                val advanceDeadline = SystemClock.elapsedRealtime() + 10_000L
                var advanced = false
                do {
                    failure.get()?.let { throw AssertionError(it) }
                    instrumentation.runOnMainSync {
                        advanced = playback!!.player.currentPosition > 0L
                    }
                    if (!advanced) SystemClock.sleep(20)
                } while (!advanced && SystemClock.elapsedRealtime() < advanceDeadline)
                assertTrue("Playback did not advance after replacement and seek", advanced)
                assertEquals("Clear output recreation must not create parallel video decoders",
                    1, maxActive.get())
                Log.i("GrandVisorSingleDecoder", "SINGLE_DECODER_SCENE_PIXELS_PASS decoder=${decoder.get()} " +
                    "maxActiveVideoDecoders=${maxActive.get()} move=PASS sourceIdentity=PASS " +
                    "overlap=PASS seek=PASS recreation=PASS outputViews=1")
            } finally { original.recycle() }
        } finally {
            instrumentation.runOnMainSync { view?.release(); playback?.release(); activity.finish() }
        }
    }

    private fun patchBrightness(bitmap: Bitmap, x: Int, y: Int): Double =
        points().map { (dx, dy) -> val c = bitmap.getPixel(x + dx, y + dy)
            (Color.red(c) + Color.green(c) + Color.blue(c)) / 3.0 }.average()

    private fun patchDifference(a: Bitmap, ax: Int, ay: Int, b: Bitmap, bx: Int, by: Int): Double =
        points().map { (dx, dy) -> val c = a.getPixel(ax + dx, ay + dy); val d = b.getPixel(bx + dx, by + dy)
            (kotlin.math.abs(Color.red(c) - Color.red(d)) + kotlin.math.abs(Color.green(c) - Color.green(d)) +
                kotlin.math.abs(Color.blue(c) - Color.blue(d))) / 3.0 }.average()

    private fun motionDifference(a: Bitmap, b: Bitmap, x: Int, y: Int): Double =
        (1..12).flatMap { row -> (1..20).map { col ->
            val px = x + col * 400 / 21
            val py = y + row * 225 / 13
            val c = a.getPixel(px, py)
            val d = b.getPixel(px, py)
            (kotlin.math.abs(Color.red(c) - Color.red(d)) +
                kotlin.math.abs(Color.green(c) - Color.green(d)) +
                kotlin.math.abs(Color.blue(c) - Color.blue(d))) / 3.0
        } }.average()

    private fun points() = (1..4).flatMap { y -> (1..6).map { x -> x * 50 to y * 40 } }

    private fun boxes(bytes: ByteArray): List<Triple<String, Int, Int>> {
        val result = mutableListOf<Triple<String, Int, Int>>()
        var offset = 0
        while (offset < bytes.size) {
            require(offset + 8 <= bytes.size)
            val size = java.nio.ByteBuffer.wrap(bytes, offset, 4).int
            require(size >= 8 && size <= bytes.size - offset)
            result += Triple(String(bytes, offset + 4, 4, Charsets.US_ASCII), offset, offset + size)
            offset += size
        }
        return result
    }
}
