package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.cast.local.ExternalPlaybackPresentation
import app.grandvisor.cast.local.ExternalPresentationOutput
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Remote input through the ordinary viewer while Media3 renders four clear camera windows. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class TvMultiviewNavigationAndroidTest {
    @Test fun cancelsFeedEditsAndScrollsLayoutsWithClearMultiviewAndBothHudPanels() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        instrumentation.setInTouchMode(false)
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
        val displayDrain = HandlerThread("GrandVisorTvFixtureDisplay").apply { start() }
        var displaySink: ImageReader? = null
        var virtualDisplay: VirtualDisplay? = null
        var wirelessPresentation: ExternalPlaybackPresentation? = null
        lateinit var feed: FeedPlayer
        try {
            val labels = listOf("broadcast", "onboard-one", "onboard-two", "onboard-three")
            val inputs = labels.mapIndexed { index, label ->
                val source = clearArchivePlaybackFixture(directory.resolve(label).apply { mkdir() },
                    repetitions = 20, asset = "tv-navigation-camera-${index % 2}.mp4")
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
                activity.viewerRemoteKey = app::routeViewerRemoteKey
                app.settings.updateDiagnosticLogging(true)
                app.settings.updateDecoderMode(DecoderMode.SINGLE)
                assertTrue(app.settings.applyPlanJSelection(PlanJSelection()))
                app.showHelp()
                app.closeHelp()
                feed = app.installOfflinePlanJArchiveProof(archive, offlineHudTiming(sessionName = "Race"),
                    activity.root.width.toFloat(), activity.root.height.toFloat())
                app.enableOfflinePlanJArchivePicker()
                assertTrue("The ordinary TV fixture must use the player window for Layout", app.inlineTvLayout)
                app.setOfflinePlanJArchiveScope(map = true, tower = true)
                app.saveNamedLayout("TV fixture layout 1")
                val seed = app.namedLayouts.single()
                val presets = listOf(seed) + (1 until NamedLayoutPresets.MAX_ITEMS).map { index ->
                    seed.copy(id = "tv-fixture-layout-$index", name = "TV fixture layout ${index + 1}")
                }
                app.importNamedLayouts(NamedLayoutPresets.encode(presets))
                assertEquals(NamedLayoutPresets.MAX_ITEMS, app.namedLayouts.size)
                app.showChrome()
                view = ComposeView(activity).also { compose ->
                    activity.root.addView(compose, FrameLayout.LayoutParams(-1, -1))
                    compose.setContent { AppTheme { Root(app) } }
                }
            }
            val app = checkNotNull(owner)
            val trace = checkNotNull(app.tvPanelTrace())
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
                var state = ""
                instrumentation.runOnMainSync {
                    state = "focus=${trace.lastFocusOwner} windowFocused=${activity.hasWindowFocus()} " +
                        "pickerOpen=${app.picker != null} cameras=${app.picker?.channels?.size} " +
                        "controlsFocused=${app.controlsFocused} chromeVisible=${app.chromeVisible}"
                }
                throw AssertionError("$label. Last observed state: $state")
            }
            fun key(code: Int) {
                val down = SystemClock.uptimeMillis()
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    val event = KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)
                    assertTrue("D-pad event $code/$action could not be delivered", automation.injectInputEvent(event, true))
                }
            }
            fun awaitTabFocus(tab: String) {
                try {
                    await("D-pad did not focus the $tab tab") { trace.lastFocusOwner == "Layout tab $tab" }
                } catch (failure: AssertionError) {
                    instrumentation.runOnMainSync {
                        failure.addSuppressed(AssertionError("Last focus: ${trace.lastFocusOwner}, active tab: ${trace.layoutSelectedTab}"))
                    }
                    throw failure
                }
            }
            await("The composed frame and initial remote focus were not ready") {
                val atlas = app.installedAtlasFor(feed)
                app.controlsFocused && !app.wantPlayFocus && atlas != null &&
                    feed.sceneCodecCorrelation.atlasFence.submittedGeneration() == atlas.generation &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying
            }

            key(KeyEvent.KEYCODE_DPAD_UP)
            await("Up from transport did not focus Feeds") {
                app.chromeVisible && app.controlsFocused && trace.lastFocusOwner == "Feeds"
            }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("OK did not open Feeds and focus the first available camera") {
                app.picker?.channels?.size == labels.size && trace.lastFocusOwner == "Picker camera" &&
                    activity.hasWindowFocus()
            }
            var pickerPosition = 0L
            lateinit var installedTiles: List<Tile>
            instrumentation.runOnMainSync {
                pickerPosition = feed.player.currentPosition
                installedTiles = app.tiles.toList()
            }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("OK did not stage the removal of the focused feed") {
                app.picker?.removing?.singleOrNull() == installedTiles.first().channel
            }
            await("The staged edit disturbed active playback or the HUD panels") {
                app.tiles.toList() == installedTiles && app.towerOpen && app.mapMode == MapMode.TRACK &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying &&
                    feed.player.currentPosition >= pickerPosition + 250L
            }
            key(KeyEvent.KEYCODE_BACK)
            await("Back did not dismiss the picker and discard the pending removal") {
                app.picker == null && app.tiles.toList() == installedTiles
            }
            await("Closing the feed picker did not return focus to Feeds") { trace.lastFocusOwner == "Feeds" }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("Reopening Feeds preserved a cancelled edit or lost camera focus") {
                app.picker?.let { it.channels?.size == labels.size && it.removing.isEmpty() && it.selected.isEmpty() } == true &&
                    trace.lastFocusOwner == "Picker camera"
            }
            key(KeyEvent.KEYCODE_BACK)
            await("Back did not return from the reopened picker") {
                app.picker == null && trace.lastFocusOwner == "Feeds"
            }
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            await("Right from Feeds did not focus Layout") { trace.lastFocusOwner == "Layout" }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("D-pad did not reach and open the Layout panel") { app.layoutSheetOpen }
            awaitTabFocus("Presets")
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            awaitTabFocus("F1 style")
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            awaitTabFocus("Saved")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("OK did not open the scrollable Saved layouts") {
                trace.layoutSelectedTab == "Saved" && trace.layoutListState?.let { state ->
                    state.canScrollForward && state.layoutInfo.totalItemsCount == NamedLayoutPresets.MAX_ITEMS + 2
                } == true
            }
            var beforeIndex = 0
            var beforeOffset = 0
            var position = 0L
            instrumentation.runOnMainSync {
                val state = checkNotNull(trace.layoutListState)
                assertTrue("The last preset should start outside the visible list",
                    state.layoutInfo.visibleItemsInfo.none { it.index == state.layoutInfo.totalItemsCount - 1 })
                beforeIndex = state.firstVisibleItemIndex
                beforeOffset = state.firstVisibleItemScrollOffset
                position = feed.player.currentPosition
            }
            repeat(12) {
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                SystemClock.sleep(45)
            }
            await("D-pad did not scroll the Saved layouts vertically") {
                trace.layoutListState?.let {
                    it.firstVisibleItemIndex > beforeIndex ||
                        it.firstVisibleItemIndex == beforeIndex && it.firstVisibleItemScrollOffset > beforeOffset
                } == true
            }
            await("Video and both HUD panels must continue with the Layout panel open") {
                app.layoutSheetOpen && app.towerOpen && app.mapMode == MapMode.TRACK &&
                    app.observedActiveVideoDecoders == 1 && feed.player.isPlaying &&
                    feed.player.currentPosition >= position + 250L
            }
            key(KeyEvent.KEYCODE_BACK)
            await("Back did not return focus to the Layout button") {
                !app.layoutSheetOpen && trace.lastFocusOwner == "Layout"
            }
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            await("Right from Layout did not focus Race Data") { trace.lastFocusOwner == "Race data" }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("OK did not open Race Data and focus its Track map tab") {
                app.mapSheetOpen && trace.lastFocusOwner == "Race data tab Track map"
            }
            key(KeyEvent.KEYCODE_BACK)
            await("Back did not return focus to the Race Data button") {
                !app.mapSheetOpen && trace.lastFocusOwner == "Race data"
            }
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            await("Down from the top bar did not return to transport") { trace.lastFocusOwner == "Transport" }
            instrumentation.runOnMainSync {
                assertEquals(labels.size, app.tiles.size)
                assertEquals(1, app.observedActiveVideoDecoders)
                assertTrue(app.towerOpen && app.mapMode == MapMode.TRACK)
            }

            lateinit var programme: Tile
            lateinit var wirelessOutput: ExternalPresentationOutput
            instrumentation.runOnMainSync {
                programme = app.tiles.single { it.feed === feed }
                val reader = ImageReader.newInstance(320, 180, PixelFormat.RGBA_8888, 2)
                displaySink = reader
                reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(displayDrain.looper))
                val display = checkNotNull(activity.getSystemService(DisplayManager::class.java)
                    .createVirtualDisplay("GrandVisor wireless fixture", 320, 180, 160, reader.surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION))
                virtualDisplay = display
                wirelessOutput = ExternalPresentationOutput(display.display.displayId, secure = false)
                app.requestExternalDisplayPlayback()
                assertFalse("The current phone picture enabled projection on a display that has not attached",
                    app.hasConfirmedClearPresentation(programme))
                val next = ExternalPlaybackPresentation(activity, display.display, app, wirelessOutput)
                wirelessPresentation = next
                next.show()
                assertFalse("Showing a window alone retired the current output", app.externalDisplayActive)
                assertTrue(app.activateExternalDisplay(wirelessOutput, display.display.name))
            }
            await("The virtual TV did not qualify the programme with one active decoder") {
                app.hasConfirmedClearPresentation(programme) && feed.player.isPlaying &&
                    app.observedActiveVideoDecoders == 1
            }
            instrumentation.runOnMainSync {
                app.setExternalDisplay(ExternalPresentationOutput(wirelessOutput.displayId, secure = false))
                assertFalse("A prior presentation on the same display qualified the replacement",
                    app.hasConfirmedClearPresentation(programme))
                android.util.Log.i("GrandVisorTvInput", "WIRELESS_PROGRAMME_OUTPUT_PROOF virtualDisplay=true decoders=1")
            }
        } finally {
            instrumentation.runOnMainSync {
                activity.viewerRemoteKey = null
                wirelessPresentation?.dismiss()
                owner?.clearExternalDisplayRequest()
                virtualDisplay?.release()
                displaySink?.setOnImageAvailableListener(null, null)
                view?.disposeComposition()
                owner?.let { app ->
                    app.settings.updateDiagnosticLogging(false)
                    app.close()
                }
                scope.cancel()
                activity.finish()
            }
            displayDrain.quitSafely()
            displayDrain.join(5000L)
            displaySink?.close()
            activity.awaitDestroyed()
            session?.close()
            directory.deleteRecursively()
            target.deleteSharedPreferences(prefsName)
        }
    }
}
