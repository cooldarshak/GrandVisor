package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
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
        val automation = instrumentation.uiAutomation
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
            fun key(code: Int) {
                val down = SystemClock.uptimeMillis()
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    val event = KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)
                    assertTrue("D-pad event $code/$action could not be delivered", automation.injectInputEvent(event, true))
                }
            }
            fun panelHas(label: String, focused: Boolean = false): Boolean {
                fun has(node: AccessibilityNodeInfo, ancestorFocused: Boolean = false): Boolean {
                    val inputFocused = node.isFocused && node.isClickable || ancestorFocused
                    if (node.isVisibleToUser && (!focused || inputFocused) &&
                        listOf(node.text, node.contentDescription).any { it?.startsWith(label) == true }) return true
                    return (0 until node.childCount).any { i -> node.getChild(i)?.let { has(it, inputFocused) } == true }
                }
                val root = automation.rootInActiveWindow ?: return false
                return root.packageName?.toString() == target.packageName && has(root)
            }
            fun awaitPanel(label: String, focused: Boolean = false) {
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                while (!panelHas(label, focused)) {
                    assertTrue("Layout did not ${if (focused) "focus" else "show"} $label",
                        SystemClock.elapsedRealtime() < deadline)
                    SystemClock.sleep(50)
                }
            }
            await("The composed frame and initial remote focus were not ready") {
                val atlas = app.installedAtlasFor(feed)
                app.controlsFocused && !app.wantPlayFocus && atlas != null &&
                    feed.sceneCodecCorrelation.atlasFence.submittedGeneration() == atlas.generation &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying
            }

            var position = 0L
            instrumentation.runOnMainSync { position = feed.player.currentPosition }
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("D-pad did not reach and open the Layout panel") { app.layoutSheetOpen }
            awaitPanel("Presets", focused = true)
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            awaitPanel("F1 style", focused = true)
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            awaitPanel("Saved", focused = true)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitPanel("Save as named layout")
            val lastPreset = "TV fixture layout 8"
            assertTrue("The last preset must start below the visible viewport", !panelHas(lastPreset))
            for (press in 0 until 24) {
                if (panelHas(lastPreset)) break
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                SystemClock.sleep(75)
            }
            awaitPanel(lastPreset)
            await("Video and both HUD panels must continue with the Layout panel open") {
                app.layoutSheetOpen && app.towerOpen && app.mapMode == MapMode.TRACK &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying &&
                    feed.player.currentPosition >= position + 250L
            }
            key(KeyEvent.KEYCODE_BACK)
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
