package app.grandvisor.scene

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Clear synthetic atlas rendered through the production scene view. This tests
 * crop and moving pixels, not AppState handoff, audio or physical presentation. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class FiveSourceSceneRelayoutAndroidTest {
    @Test fun retainedFourthSourceMovesAfterFiveWindowsBecomeOne() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val clip = File.createTempFile("five-source-atlas", ".mp4", activity.cacheDir)
        var player: ExoPlayer? = null
        var view: SingleDecoderSceneView? = null
        val error = AtomicReference<String?>(null)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val initialized = AtomicInteger()
        val submitted = AtomicReference<VideoScene?>()
        val windows = (0..4).map { index -> VideoWindow(10 + index, index, index * 160f, 0f, 160f, 90f, index.toFloat()) }
        fun scene(cells: List<VideoWindow>) = VideoScene(800f, 600f, 1600, 180, 5, cells)
        val five = scene(windows)
        val survivor = scene(listOf(windows[3].copy(x = 0f, y = 0f, width = 640f, height = 360f)))
        fun captureUntil(predicate: (Bitmap) -> Boolean): Bitmap {
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            do {
                error.get()?.let { throw AssertionError(it) }
                var image: Bitmap? = null
                instrumentation.runOnMainSync { if (view?.isAvailable == true) image = view?.getBitmap(800, 600) }
                image?.let { if (predicate(it)) return it else it.recycle() }
                SystemClock.sleep(50)
            } while (SystemClock.elapsedRealtime() < deadline)
            throw AssertionError("Expected marked scene pixels were not observed")
        }
        try {
            instrumentation.context.assets.open("five-source-atlas.mp4").use { input -> clip.outputStream().use { input.copyTo(it) } }
            instrumentation.runOnMainSync {
                player = ExoPlayer.Builder(activity).build().apply {
                    addListener(object : Player.Listener {
                        override fun onPlayerError(failure: PlaybackException) { error.set(failure.errorCodeName) }
                    })
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, name: String,
                            initializedTimestampMs: Long, initializationDurationMs: Long) {
                            initialized.incrementAndGet()
                            val count = active.incrementAndGet()
                            peak.updateAndGet { maxOf(it, count) }
                        }
                        override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, name: String) { active.decrementAndGet() }
                    })
                    setMediaSource(ProgressiveMediaSource.Factory(FileDataSource.Factory())
                        .createMediaSource(MediaItem.fromUri(Uri.fromFile(clip))))
                    repeatMode = Player.REPEAT_MODE_ONE
                }
                view = SingleDecoderSceneView(activity).apply {
                    onFailure = { error.set(it) }
                    onSceneSubmitted = { submitted.set(it) }
                }
                activity.root.addView(view, FrameLayout.LayoutParams(-1, -1))
                view!!.bind(player!!, five)
                player!!.prepare()
                player!!.play()
            }
            captureUntil { bitmap ->
                submitted.get() == five && (0..4).all { index ->
                    markerMatches(bitmap.getPixel(index * 160 + 32, 18), index)
                }
            }.recycle()
            instrumentation.runOnMainSync { view!!.bind(player!!, survivor) }
            val initial = captureUntil { bitmap ->
                submitted.get() == survivor && markerMatches(bitmap.getPixel(128, 72), 3) &&
                    Color.red(bitmap.getPixel(700, 450)) < 10 && Color.green(bitmap.getPixel(700, 450)) < 10 &&
                    Color.blue(bitmap.getPixel(700, 450)) < 10
            }
            try {
                captureUntil { bitmap -> markerMatches(bitmap.getPixel(128, 72), 3) &&
                    motionDifference(initial, bitmap) > 4.0 }.recycle()
            } finally { initial.recycle() }
            assertEquals("The retained atlas must keep the same decoder", 1, initialized.get())
            assertEquals("The scene must never run parallel video decoders", 1, peak.get())
            assertTrue("The surviving window must still address source 3", submitted.get()?.windows?.singleOrNull()?.source == 3)
        } finally {
            instrumentation.runOnMainSync { view?.release(); player?.release(); activity.finish() }
            clip.delete()
        }
    }

    private fun markerMatches(pixel: Int, index: Int): Boolean {
        val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
        return when (index) {
            0 -> r > 180 && g < 80 && b < 80
            1 -> r < 80 && g > 180 && b < 80
            2 -> r < 80 && g < 80 && b > 180
            3 -> r > 180 && g > 180 && b < 80
            else -> r > 180 && g < 80 && b > 180
        }
    }

    private fun motionDifference(a: Bitmap, b: Bitmap): Double =
        (2..8).flatMap { row -> (1..12).map { col ->
            val x = col * 640 / 13; val y = row * 360 / 10
            val p = a.getPixel(x, y); val q = b.getPixel(x, y)
            (kotlin.math.abs(Color.red(p) - Color.red(q)) +
                kotlin.math.abs(Color.green(p) - Color.green(q)) +
                kotlin.math.abs(Color.blue(p) - Color.blue(q))) / 3.0
        } }.average()
}
