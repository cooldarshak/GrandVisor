package app.grandvisor

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import java.io.File
import kotlin.math.roundToInt
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SingleFeedRelayoutAndroidTest {
    @Test
    fun deferredClearSourceDoesNotStartOrdinaryPlayer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val inflater = android.view.LayoutInflater.from(instrumentation.targetContext)
            for (layout in listOf(R.layout.player_surface, R.layout.player_texture)) {
                val tile = inflater.inflate(layout, null) as androidx.media3.ui.PlayerView
                assertTrue(tile.subtitleView != null)
                assertTrue(tile.videoSurfaceView != null)
                assertTrue(tile.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller) == null)
            }
            val feed = FeedPlayer(instrumentation.targetContext,
                PlayInfo("https://offline.invalid/synthetic-clear.m3u8", null, "HLS"),
                "", "", "PitwallOfflineProof", false, false, "en",
                startWithVideo = false, deferClearOrdinaryPrepare = true)
            try {
                assertTrue(feed.deferredClearOrdinarySource)
                assertTrue(feed.isParkedArchiveProgramme)
                assertEquals(0, feed.player.mediaItemCount)
                assertEquals(0, feed.activeVideoDecoderCount)
                assertEquals(Player.STATE_IDLE, feed.player.playbackState)
            } finally { feed.release() }
        }
    }

    @Test
    fun removingTheMainTileRefitsTheSurvivingDirectFeedAndKeepsItFittedOnResize() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val prefsName = "single_feed_relayout_test"
        target.deleteSharedPreferences(prefsName)
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(if (name == "f1mv") prefsName else name, mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        instrumentation.runOnMainSync {
            val app = AppState(context, scope, "PitwallOfflineProof", "0") {}
            try {
                val width = 1536f
                val height = 716f
                app.installOfflineHudProof(offlineHudTiming(), 0L, width, height,
                    withTower = false, mode = MapMode.OFF)
                fun addTile(id: Int): Tile {
                    val player = FeedPlayer(context, PlayInfo("https://offline.invalid/hud.mpd", null, "DASH"),
                        "", "", "PitwallOfflineProof", false, false, "en",
                        startWithVideo = false, offlineHudProof = true)
                    return Tile(id, 900_001L, Channel("Camera $id", id, id == 1), player)
                        .also { app.tiles.add(it) }
                }

                val first = addTile(1)
                val survivor = addTile(2)
                app.chooseLayout(LayoutMode.FEATURED)
                app.layoutIfRequested(width, height)
                val oldWidth = survivor.w

                app.remove(first)
                assertSame(survivor, app.tiles.single())
                assertTrue(app.automaticSingleFeedLayout)
                assertTrue(survivor.w > oldWidth)
                assertFitted(survivor, width, height)

                for ((resizedWidth, resizedHeight) in listOf(1536f to 700f, 716f to 1536f)) {
                    app.onCanvasResized(resizedWidth, resizedHeight)
                    app.layoutIfRequested(resizedWidth, resizedHeight)
                    assertFitted(survivor, resizedWidth, resizedHeight)
                }
            } finally {
                scope.cancel()
                app.stopAll()
                target.deleteSharedPreferences(prefsName)
            }
        }
    }

    @Test
    fun removingFourOnboardsPresentsBroadcastOutToTheTowerWithoutTogglingIt() {
        assertBroadcastEdges(initialCount = 1)
        assertBroadcastEdges(initialCount = 5)
        assertBroadcastEdges(initialCount = 5, individualRemovals = true)
    }

    private fun assertBroadcastEdges(initialCount: Int, individualRemovals: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(target, SingleDecoderSceneTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val prefsName = "five_feed_relayout_test"
        target.deleteSharedPreferences(prefsName)
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(if (name == "f1mv") prefsName else name, mode)
        }
        val clip = File.createTempFile("broadcast-edges", ".mp4", target.cacheDir)
        var app: AppState? = null
        val points = mutableListOf<Pair<Int, Int>>()
        try {
            instrumentation.context.assets.open("single-feed-motion.mp4").use { input ->
                clip.outputStream().use { input.copyTo(it) }
            }
            instrumentation.waitForIdleSync()
            lateinit var state: AppState
            lateinit var tiles: List<Tile>
            val width = minOf(activity.root.width, 1000).toFloat()
            val height = minOf(activity.root.height, (width * 1080 / 2316).roundToInt()).toFloat()
            instrumentation.runOnMainSync {
                state = AppState(context, scope, "PitwallOfflineProof", "0") {}
                app = state
                state.installOfflineHudProof(offlineHudTiming(), 0L, width, height)
                state.chooseLayout(LayoutMode.FEATURED)
                state.chooseSnap(true)
                tiles = (1..initialCount).map { id ->
                    val feed = FeedPlayer(context, PlayInfo("https://offline.invalid/hud.mpd", null, "DASH"),
                        "", "", "PitwallOfflineProof", false, false, "en", startWithVideo = false, offlineHudProof = true)
                    Tile(id, 900_001L, Channel("Camera $id", id, id == 1), feed).also { state.tiles.add(it) }
                }
                state.layoutIfRequested(width, height)
                assertTrue("Tower and map must be on before playback", state.towerOpen && state.mapMode == MapMode.TRACK)
                val view = ComposeView(activity)
                activity.root.addView(view, FrameLayout.LayoutParams(width.toInt(), height.toInt()))
                view.setContent {
                    AppTheme { Box(Modifier.fillMaxSize()) { PlaybackVideoCanvas(state, width, height) } }
                }
                // A five-selection SINGLE viewer without an installed atlas
                // renders a preparing panel until the real fallback policy
                // admits a specific ordinary player. This fixture has no
                // composed atlas; use that production recovery route instead
                // of manually enabling a decoder behind the preparing panel.
                // The full-fixture A1ComposedRelayoutAndroidTest separately
                // proves a genuine moving five-camera atlas -> direct handoff.
                val broadcast = tiles.first()
                if (initialCount > 1) {
                    state.failSingleDecoderScene("Synthetic direct fallback proof")
                    assertSame(broadcast, state.preparingPreviewTile)
                    assertTrue(state.awaitingLocalMultiview)
                    assertTrue(tiles.drop(1).none { it.feed.showingVideo })
                } else {
                    broadcast.feed.setProtectedCompositionVideoRole(true, width.toInt(), height.toInt())
                }
                broadcast.feed.player.apply {
                    setMediaSource(ProgressiveMediaSource.Factory(FileDataSource.Factory())
                        .createMediaSource(MediaItem.fromUri(Uri.fromFile(clip))))
                    repeatMode = Player.REPEAT_MODE_ONE
                    prepare()
                    play()
                }
            }
            instrumentation.waitForIdleSync()
            val player = tiles.first().feed.player
            assertMovingPixels(activity, state, tiles.first(), width, height, "before removal (feeds=$initialCount)")
            instrumentation.runOnMainSync {
                val broadcast = tiles.first()
                val oldWidth = broadcast.w
                val origin = IntArray(2)
                activity.root.getLocationOnScreen(origin)
                when {
                    initialCount == 1 -> state.applyVideoBudget()
                    individualRemovals -> tiles.drop(1).forEach(state::remove)
                    else -> state.applyPickedFeedBatch(broadcast.contentId, tiles.drop(1), emptyList(), false)
                }
                assertTrue("Fixture broadcast must have its video track enabled", broadcast.feed.showingVideo)
                assertSame(broadcast, state.tiles.single())
                assertSame("Removal must retain the playing direct player", player, broadcast.feed.player)
                assertTrue(state.towerOpen && state.mapMode == MapMode.TRACK)
                val expectedWidth = minOf(state.towerSpot.x, height * 16f / 9f)
                if (initialCount > 1) assertTrue("Expected growth into the old onboard area", expectedWidth > oldWidth)
                assertEquals(expectedWidth, broadcast.w, 1f)
                val expectedHeight = expectedWidth * 9f / 16f
                val left = origin[0] + (state.towerSpot.x - expectedWidth) / 2
                val top = origin[1] + (height - expectedHeight) / 2
                // The synthetic clip has a yellow border on all four sides.
                for ((x, y) in listOf(.02f to .5f, .98f to .5f, .5f to .02f, .5f to .98f)) {
                    points.add((left + expectedWidth * x).roundToInt() to (top + expectedHeight * y).roundToInt())
                }
            }
            var sampledColors = emptyList<Int>()
            val deadline = SystemClock.elapsedRealtime() + 45_000
            do {
                val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: continue
                val edgesVisible = try {
                    sampledColors = points.map { (x, y) -> screenshot.getPixel(x, y) }
                    sampledColors.all { pixel ->
                        Color.red(pixel) > 160 && Color.green(pixel) > 160 && Color.blue(pixel) < 100
                    }
                } finally { screenshot.recycle() }
                if (edgesVisible) {
                    assertMovingPixels(activity, state, tiles.first(), width, height, "after removal (feeds=$initialCount)")
                    return
                }
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            throw AssertionError("Broadcast from $initialCount feeds: individualRemovals=$individualRemovals, missing picture edges at $points, colors=$sampledColors")
        } finally {
            instrumentation.runOnMainSync {
                activity.root.removeAllViews()
                scope.cancel()
                app?.stopAll()
                activity.finish()
            }
            check(activity.awaitDestroyed())
            clip.delete()
            target.deleteSharedPreferences(prefsName)
        }
    }

    /** Screenshot samples witness changing decoded pixels; player position is
     * checked separately and is not treated as a presentation witness. */
    private fun assertMovingPixels(activity: SingleDecoderSceneTestActivity, state: AppState,
        tile: Tile, width: Float, height: Float, phase: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        var first: List<Int>? = null
        var firstPosition = -1L
        var lastWitness = ""
        var maximumDifference = 0.0
        do {
            var playing = false
            var position = -1L
            val bounds = FloatArray(4)
            instrumentation.runOnMainSync {
                val origin = IntArray(2)
                activity.root.getLocationOnScreen(origin)
                val preview = state.preparingPreviewTile === tile
                val presented = if (preview) {
                    val w = minOf(width, height * 16f / 9f)
                    Slot((width - w) / 2f, (height - w * 9f / 16f) / 2f, w)
                } else Slot(tile.x, tile.y, tile.w)
                bounds[0] = origin[0] + presented.x
                bounds[1] = origin[1] + presented.y
                bounds[2] = presented.w
                bounds[3] = presented.w * 9f / 16f
                playing = tile.feed.player.isPlaying
                position = tile.feed.player.currentPosition
                lastWitness = "preview=$preview playing=$playing position=$position firstFrame=${tile.feed.hasRenderedFirstFrame} " +
                    "activeDecoders=${state.observedActiveVideoDecoders} playerState=${tile.feed.player.playbackState} bounds=${bounds.toList()}"
                assertTrue("Fixture must not acquire parallel video decoders", state.observedActiveVideoDecoders <= 1)
            }
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            if (playing && screenshot != null && bounds[2] > 0f && bounds[3] > 0f) {
                val samples = try {
                    (1..6).flatMap { row -> (1..10).map { col ->
                        val x = (bounds[0] + bounds[2] * col / 11f).roundToInt().coerceIn(0, screenshot.width - 1)
                        val y = (bounds[1] + bounds[3] * row / 7f).roundToInt().coerceIn(0, screenshot.height - 1)
                        screenshot.getPixel(x, y)
                    } }
                } finally { screenshot.recycle() }
                // Do not use a blank or preparing screen as the baseline.
                if (samples.count { pixel ->
                        val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                        maxOf(r, g, b) - minOf(r, g, b) > 35
                    } < 10) {
                    SystemClock.sleep(100)
                    continue
                }
                val before = first
                if (before == null) { first = samples; firstPosition = position }
                else {
                    val difference = before.zip(samples).map { (a, b) ->
                        (kotlin.math.abs(Color.red(a) - Color.red(b)) +
                            kotlin.math.abs(Color.green(a) - Color.green(b)) +
                            kotlin.math.abs(Color.blue(a) - Color.blue(b))) / 3.0
                    }.average()
                    maximumDifference = maxOf(maximumDifference, difference)
                    if (position != firstPosition && difference > 4.0) return
                }
            } else screenshot?.recycle()
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Direct marked video did not show moving pixels $phase: $lastWitness maximumDifference=$maximumDifference")
    }

    private fun assertFitted(tile: Tile, width: Float, height: Float) {
        val pictureWidth = minOf(width, height * 16f / 9f)
        assertTrue(tile.hasLayoutSlot)
        assertEquals(pictureWidth, tile.w, 0.01f)
        assertEquals(pictureWidth * 9f / 16f, tile.h, 0.01f)
        assertEquals((width - tile.w) / 2f, tile.x, 0.01f)
        assertEquals((height - tile.h) / 2f, tile.y, 0.01f)
    }
}
