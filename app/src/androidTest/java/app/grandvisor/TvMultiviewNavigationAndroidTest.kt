package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import app.grandvisor.tiled.CmafBoxInspector
import app.grandvisor.tiled.CmafHttpReader
import app.grandvisor.tiled.HevcArchiveVodSession
import app.grandvisor.tiled.clearArchivePlaybackFixture
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Remote input through the ordinary viewer while Media3 renders two clear camera windows. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class TvMultiviewNavigationAndroidTest {
    @Test fun scrollsTheLayoutPanelWithoutStoppingClearMultiviewOrEitherHudPanel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        assertTrue("This test must run on the Android TV emulator", isTvDevice(target))
        val directory = Files.createTempDirectory(target.cacheDir.toPath(), "tv-navigation").toFile()
        val prefsName = "tv-multiview-navigation-test"
        target.deleteSharedPreferences(prefsName)
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(if (name == "f1mv") prefsName else name, mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val activity = instrumentation.startActivitySync(Intent(target, SingleDecoderSceneTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        var owner: AppState? = null
        var session: HevcArchiveVodSession? = null
        var view: ComposeView? = null
        lateinit var feed: FeedPlayer
        try {
            val labels = listOf("broadcast", "onboard")
            val inputs = labels.mapIndexed { index, label ->
                val source = clearArchivePlaybackFixture(directory.resolve(label).apply { mkdir() },
                    repetitions = 20, asset = "tv-navigation-camera-$index.mp4")
                HevcArchiveVodSession.Input(label, source.playlist, null, source.init,
                    CmafBoxInspector.inspect(source.init), checkNotNull(source.playlist.segments.first().initializationSegment))
            }
            val archive = HevcArchiveVodSession(CmafHttpReader(FileDataSource.Factory()), inputs, labels.first())
            session = archive
            archive.configureNativeBudget(target)
            archive.prepare(0L)
            assertEquals(labels, archive.sourceLabels)
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val app = AppState(context, scope, "OfflineTVNavigation", "0") {}
                owner = app
                app.settings.updateDiagnosticLogging(false)
                app.settings.updateDecoderMode(DecoderMode.SINGLE)
                assertTrue(app.settings.applyPlanJSelection(PlanJSelection()))
                app.showHelp()
                app.closeHelp()
                feed = app.installOfflinePlanJArchiveProof(archive, offlineHudTiming(sessionName = "Race"),
                    activity.root.width.toFloat(), activity.root.height.toFloat())
                app.setOfflinePlanJArchiveScope(map = true, tower = true)
                repeat(8) { app.saveNamedLayout("TV fixture layout ${it + 1}") }
                app.showChrome()
                view = ComposeView(activity).also { compose ->
                    activity.root.addView(compose, FrameLayout.LayoutParams(-1, -1))
                    compose.setContent { AppTheme { ViewerScreen(app) } }
                }
            }
            val app = checkNotNull(owner)
            fun await(label: String, condition: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 25_000L
                do {
                    var ready = false
                    instrumentation.runOnMainSync {
                        check(feed.player.playerError == null) { feed.player.playerError.toString() }
                        ready = condition()
                    }
                    if (ready) return
                    SystemClock.sleep(40)
                } while (SystemClock.elapsedRealtime() < deadline)
                throw AssertionError(label)
            }
            await("The composed frame and initial remote focus were not ready") {
                val atlas = app.installedAtlasFor(feed)
                app.controlsFocused && !app.wantPlayFocus && atlas != null &&
                    feed.sceneCodecCorrelation.atlasFence.submittedGeneration() == atlas.generation &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying
            }

            var position = 0L
            instrumentation.runOnMainSync { position = feed.player.currentPosition }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            await("D-pad did not reach and open the Layout panel") { app.layoutSheetOpen }
            instrumentation.waitForIdleSync()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            instrumentation.waitForIdleSync()
            @Suppress("DEPRECATION")
            val scrolled = instrumentation.uiAutomation.executeAndWaitForEvent({
                repeat(12) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN) }
            }, { event ->
                event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED &&
                    event.packageName?.toString() == target.packageName
            }, 5_000L)
            @Suppress("DEPRECATION")
            scrolled.recycle()
            await("Video and both HUD panels must continue with the Layout panel open") {
                app.layoutSheetOpen && app.towerOpen && app.mapMode == MapMode.TRACK &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying &&
                    feed.player.currentPosition >= position + 250L
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await("Back did not dismiss Layout") { !app.layoutSheetOpen }
            instrumentation.runOnMainSync {
                assertEquals(2, app.tiles.size)
                assertEquals(1, app.observedActiveVideoDecoders)
                assertTrue(app.towerOpen && app.mapMode == MapMode.TRACK)
            }
        } finally {
            instrumentation.runOnMainSync {
                view?.disposeComposition()
                owner?.close()
                scope.cancel()
                activity.finish()
            }
            activity.awaitDestroyed()
            session?.close()
            directory.deleteRecursively()
            target.deleteSharedPreferences(prefsName)
        }
    }
}
