package app.grandvisor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.FormatListNumbered
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.requestFocus
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television", sdk = [34])
@OptIn(ExperimentalTestApi::class)
class PlayerControlsFocusTest {
    @get:Rule val rule = createComposeRule()

    @Test fun playbackAndCatalogueNeverShareATransitionFrame() {
        val watching = mutableStateOf(false)
        val lifetimes = mutableListOf<String>()
        @androidx.compose.runtime.Composable
        fun Destination(name: String) {
            androidx.compose.runtime.DisposableEffect(name) {
                lifetimes += "+$name"
                onDispose { lifetimes += "-$name" }
            }
            Text(name)
        }
        rule.setContent {
            PlaybackDestination(watching.value, false,
                viewer = { Destination("player") }, browse = { Destination("catalogue") })
        }
        rule.onNodeWithText("catalogue").assertExists()
        rule.runOnIdle { watching.value = true }
        rule.onNodeWithText("player").assertExists()
        rule.onNodeWithText("catalogue").assertDoesNotExist()
        rule.runOnIdle { watching.value = false }
        rule.onNodeWithText("catalogue").assertExists()
        rule.onNodeWithText("player").assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(listOf("+catalogue", "-catalogue", "+player", "-player", "+catalogue"), lifetimes)
        }
    }

    @Test fun inlinePickerAndFeedChangesKeepOneViewerAttachment() {
        val picker = mutableStateOf(false)
        val feedCount = mutableStateOf(1)
        var attached = 0
        var detached = 0
        rule.setContent {
            PlaybackDestination(true, picker.value, viewer = {
                androidx.compose.runtime.DisposableEffect(Unit) {
                    attached++
                    onDispose { detached++ }
                }
                Text("Playing " + feedCount.value)
            }, browse = { Text("catalogue") })
        }
        rule.runOnIdle { picker.value = true }
        rule.runOnIdle {
            assertEquals(1, attached)
            assertEquals(0, detached)
            feedCount.value = 5
        }
        rule.runOnIdle { picker.value = false }
        rule.onNodeWithText("Playing 5").assertExists()
        rule.runOnIdle {
            assertEquals(1, attached)
            assertEquals(0, detached)
        }
    }

    @Test fun promptsMountOnDemandAndReleaseAfterExit() {
        val visible = mutableStateOf(false)
        var exiting = false
        rule.setContent {
            val transition = rememberOverlayTransition(visible.value)
            if (transition != null) {
                if (!visible.value) SideEffect { exiting = true }
                Text("mounted")
                AnimatedVisibility(visibleState = transition) { Text("prompt") }
            }
        }
        rule.onNodeWithText("mounted").assertDoesNotExist()
        rule.runOnIdle { visible.value = true }
        rule.onNodeWithText("prompt").assertExists()
        rule.runOnIdle { visible.value = false }
        rule.onNodeWithText("mounted").assertDoesNotExist()
        rule.runOnIdle { assertTrue(exiting) }
    }

    @Test fun overlappingTouchesHoldScaleUntilLastReleaseAndPreservePickerIntent() {
        lateinit var scale: ControlPressScale
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val control = checkNotNull(rememberControlFeedback())
            SideEffect { scale = control.pressScale(0.97f) }
        }
        val intents = mutableListOf<Boolean>()
        val source = PressIntentSource(onPressedChanged = scale::setPressed) { intents += it }
        val a = PressInteraction.Press(Offset.Zero)
        val b = PressInteraction.Press(Offset(1f, 1f))
        rule.runOnIdle {
            source.tryEmit(a)
            source.tryEmit(b)
            source.tryEmit(PressInteraction.Release(a))
        }
        rule.mainClock.advanceTimeBy(Motion.PRESS_MS + 48L)
        rule.runOnIdle {
            assertEquals(0.97f, scale.value, 0f)
            assertEquals(listOf(true, true), intents)
            source.tryEmit(PressInteraction.Cancel(b))
        }
        rule.mainClock.advanceTimeBy(Motion.PRESS_MS + 48L)
        rule.runOnIdle {
            assertEquals(1f, scale.value, 0f)
            assertEquals(listOf(true, true, false), intents)
        }
    }

    @Test fun overtakePredictorAndSmartDirectorHaveIndependentDpadBranches() {
        val context = RuntimeEnvironment.getApplication()
        val job = kotlinx.coroutines.SupervisorJob()
        val owner = AppState(context, kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main.immediate),
            "OfflineOvertakes", "0") {}
        val initialMode = owner.settings.directorMode
        val initialOptions = owner.settings.overtakeOptions
        val initialOvertakeMaster = owner.settings.overtakeAlertsEnabled
        val initialDirectorViews = owner.settings.directorViews
        try {
            owner.setDirectorMode(DirectorMode.OFF)
            owner.settings.updateOvertakeAlertsEnabled(false)
            rule.setContent { AppTheme { Column(Modifier.verticalScroll(rememberScrollState())) { OvertakeSettingsPanel(owner) } } }
            val predictor = rule.onNodeWithText("Overtake predictor")
            val predictedPass = rule.onNodeWithText("Predicted pass alerts")
            val battlePair = rule.onNodeWithText("Auto-open chasing onboard")
            predictor.requestFocus().assertIsOff().assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
            predictor.assertIsOn().assertIsFocused()
            rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            predictedPass.assertIsFocused()
            assertTrue(predictedPass.fetchSemanticsNode().boundsInRoot.left > predictor.fetchSemanticsNode().boundsInRoot.left)
            battlePair.assertDoesNotExist()
            rule.runOnIdle {
                assertEquals(initialOptions, owner.settings.activeOvertakeOptions)
                assertEquals(DirectorMode.OFF, Settings(context).directorMode)
            }
            predictor.requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
            predictedPass.assertDoesNotExist()
            val director = rule.onNodeWithText("Smart Director")
            director.requestFocus().assertIsOff().assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
            director.assertIsOn().assertIsFocused()
            rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            rule.onNodeWithText(DirectorView.entries.first().title).assertIsFocused()
            rule.runOnIdle {
                assertEquals(DirectorMode.AUTO, Settings(context).directorMode)
                assertEquals(initialOptions, owner.settings.overtakeOptions)
                assertFalse(owner.settings.activeOvertakeOptions.enabled)
            }
            DirectorView.entries.forEach { rule.onNodeWithText(it.title).assertExists() }
            rule.onNodeWithText("Fastest laps").assertDoesNotExist()
            battlePair.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.runOnIdle {
                assertEquals(initialDirectorViews - DirectorView.PREDICTOR +
                    if (DirectorView.PREDICTOR in initialDirectorViews) emptySet() else setOf(DirectorView.PREDICTOR),
                    Settings(context).directorViews)
            }
            predictor.requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
            predictor.assertIsOn()
            director.requestFocus()
            director.performKeyInput { pressKey(Key.DirectionCenter) }
            director.assertIsOff().assertIsFocused()
            predictor.assertIsOn()
            battlePair.assertDoesNotExist()
            rule.runOnIdle {
                assertEquals(DirectorMode.OFF, Settings(context).directorMode)
                assertEquals(initialOptions, owner.settings.overtakeOptions)
                assertTrue(Settings(context).overtakeAlertsEnabled)
                assertEquals(initialOptions, owner.settings.activeOvertakeOptions)
            }
        } finally {
            DirectorView.entries.forEach { owner.setDirectorView(it, it in initialDirectorViews) }
            owner.setDirectorMode(initialMode)
            owner.settings.updateOvertakeAlertsEnabled(initialOvertakeMaster)
            owner.close()
            job.cancel()
        }
    }

    @Test fun smartDirectorKeepsEveryPitVisitVisibleUntilItsOwnExit() {
        val context = RuntimeEnvironment.getApplication()
        val job = kotlinx.coroutines.SupervisorJob()
        val owner = AppState(context, kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main.immediate),
            "OfflinePitStops", "0") {}
        val initialMode = owner.settings.directorMode
        val first = DirectorPitVisit("4", 2_000L)
        val second = DirectorPitVisit("16", 2_050L)
        try {
            owner.setDirectorMode(DirectorMode.SUGGEST)
            rule.setContent { AppTheme { SmartDirectorPitStatus(owner) } }
            rule.runOnIdle {
                owner.setDirectorPitTrial(armed = true)
                assertFalse(owner.directorPitTrialArmed)
            }
            rule.runOnIdle { owner.directorPitTick(owner.hudClockEpoch, DirectorPitFrame(listOf(first, second), emptyMap())) }
            rule.onNodeWithText("In the pits · 4, 16").assertExists()
            rule.runOnIdle { owner.directorPitTick(owner.hudClockEpoch, DirectorPitFrame(listOf(second), mapOf("4" to 3_000L))) }
            rule.onNodeWithText("In the pits · 16").assertExists()
            rule.onNodeWithText("In the pits · 4, 16").assertDoesNotExist()
        } finally {
            owner.setDirectorMode(initialMode)
            owner.close()
            job.cancel()
        }
    }

    @Test fun tvPickerEntersFirstCameraAndJumpsFromRowEdgeToApply() {
        val context = RuntimeEnvironment.getApplication()
        val pm = org.robolectric.Shadows.shadowOf(context.packageManager)
        pm.setSystemFeature("android.software.leanback", true)
        val job = kotlinx.coroutines.SupervisorJob()
        val owner = AppState(context, kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main.immediate),
            "OfflinePicker", "0") {}
        try {
            val first = Channel("Driver A", 1, racingNumber = 1, tla = "AAA")
            val second = Channel("Driver B", 2, racingNumber = 2, tla = "BBB")
            val picker = FeedPicker(1L, "Replay", false)
            rule.setContent { AppTheme { FeedPickerSheet(owner, picker) } }
            rule.onNodeWithContentDescription("Close camera picker").assertIsFocused()
            rule.runOnIdle {
                picker.channels = listOf(first, second)
                picker.selected.add(first)
            }
            val left = rule.onNodeWithContentDescription("AAA", substring = true)
            left.assertIsDisplayed().assertIsFocused()
            left.performKeyInput { pressKey(Key.DirectionRight) }
            val right = rule.onNodeWithContentDescription("BBB", substring = true)
            right.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
            val apply = rule.onNodeWithText("Watch 1 feed")
            apply.assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
            right.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
            apply.assertIsFocused()
            rule.runOnIdle { picker.channels = listOf(first) }
            // The old row-end target has been recycled. Left must not call it.
            apply.performKeyInput { pressKey(Key.DirectionLeft) }
            rule.runOnIdle { picker.channels = emptyList() }
            rule.onNodeWithContentDescription("Close camera picker").assertIsFocused()
            rule.runOnIdle { picker.channels = listOf(first, second) }
            left.assertIsFocused()
            assertEquals(listOf(first), picker.selected.toList())
        } finally {
            owner.close()
            job.cancel()
            pm.setSystemFeature("android.software.leanback", false)
        }
    }

    @Test fun styleSelectionKeepsRemoteFocusAndIndependentColorMode() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Settings(context)
        val initial = settings.appearance
        val originalStyle = settings.style
        try {
            rule.setContent {
                AppTheme(settings.appearance, settings.style) {
                    LazyColumn {
                        item {
                            Column {
                                StyleChoices(settings)
                                SwitchRow("Test switch", true) {}
                            }
                        }
                    }
                }
            }
            for (mode in AppAppearance.entries) {
                rule.runOnIdle { settings.updateAppearance(mode) }
                rule.onNodeWithText("Default").requestFocus()
                for (style in AppStyle.entries) {
                    if (style != AppStyle.DEFAULT) rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
                    rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
                    rule.onNodeWithText(style.label).assertIsFocused().assertIsSelected().assertIsDisplayed()
                    rule.runOnIdle {
                        val restored = Settings(context)
                        assertEquals(mode, restored.appearance)
                        assertEquals(style, restored.style)
                    }
                }
            }
        } finally {
            rule.runOnIdle {
                settings.updateStyle(originalStyle)
                settings.updateAppearance(initial)
            }
        }
    }

    @Test fun changingThemesKeepsTheSameFocusedActionAndPanelControls() {
        val style = mutableStateOf(AppStyle.DEFAULT)
        val mode = mutableStateOf(AppAppearance.DARK)
        val focus = FocusRequester()
        var activations = 0
        rule.setContent {
            AppTheme(mode.value, style.value) {
                Column(Modifier.panelFinish(22.dp)) {
                    Text("Belgian Grand Prix", style = UiType.largeTitle)
                    PrimaryButton("Watch race", modifier = Modifier.focusRequester(focus)) { activations++ }
                    PlayerSheetTabs(listOf("Track map", "Timing tower"), "Track map", {})
                    SwitchRow("Team radio", true) {}
                }
            }
        }
        rule.runOnIdle { focus.requestFocus() }
        val action = rule.onNodeWithText("Watch race")
        val initialBounds = action.fetchSemanticsNode().boundsInRoot.size
        for (appearance in AppAppearance.entries) for (theme in AppStyle.entries) {
            rule.runOnIdle { mode.value = appearance; style.value = theme }
            action.assertIsDisplayed().assertIsFocused()
            assertEquals(initialBounds, action.fetchSemanticsNode().boundsInRoot.size)
            rule.onNodeWithText("Track map").assertIsSelected().assertIsDisplayed()
            rule.onNodeWithText("Team radio").assertIsOn().assertIsDisplayed()
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        }
        rule.runOnIdle { assertEquals(AppAppearance.entries.size * AppStyle.entries.size, activations) }
    }

    @Test fun compactControlsNavigateAndActivateWithTheRemote() {
        val play = FocusRequester()
        val actions = mutableListOf<String>()
        val style = mutableStateOf(AppStyle.DEFAULT)
        val appearance = mutableStateOf(AppAppearance.LIGHT)
        rule.setContent {
            AppTheme(appearance.value, style.value) {
                Row {
                    PlaybackControl("Pause", Modifier.focusRequester(play), icon = Icons.Rounded.Pause) { actions += "pause" }
                    PlaybackControl("Video quality 1080p", value = "1080p") { actions += "quality" }
                    PlaybackControl("Closed captions off", icon = Icons.Rounded.ClosedCaption) { actions += "captions" }
                    PlaybackControl("Audio", icon = Icons.Rounded.VolumeUp) { actions += "audio" }
                }
            }
        }
        for (mode in AppAppearance.entries) for (theme in AppStyle.entries) {
            rule.runOnIdle {
                style.value = theme
                appearance.value = mode
                actions.clear()
            }
            rule.runOnIdle { play.requestFocus() }
            for (label in listOf("Video quality 1080p", "Closed captions off", "Audio")) {
                rule.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
                rule.onNodeWithContentDescription(label).assertIsFocused()
                rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            }
            rule.runOnIdle { assertEquals(listOf("quality", "captions", "audio"), actions) }
        }
    }

    @Test fun mapAndTowerQuickTogglesStayFocusableAndReportState() {
        val mapFocus = FocusRequester()
        val mapVisible = mutableStateOf(true)
        val towerVisible = mutableStateOf(false)
        rule.setContent {
            AppTheme(AppAppearance.LIGHT) {
                Row {
                    PlayerOverlayToggle(Icons.Rounded.Map, "track map", mapVisible.value,
                        Modifier.focusRequester(mapFocus)) { mapVisible.value = !mapVisible.value }
                    PlayerOverlayToggle(Icons.Rounded.FormatListNumbered, "timing tower", towerVisible.value) {
                        towerVisible.value = !towerVisible.value
                    }
                }
            }
        }
        rule.runOnIdle { mapFocus.requestFocus() }
        rule.onNodeWithContentDescription("Hide track map").assertIsOn()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.onNodeWithContentDescription("Show track map").assertIsOff().assertIsFocused()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        rule.onNodeWithContentDescription("Show timing tower").assertIsOff().assertIsFocused()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.onNodeWithContentDescription("Hide timing tower").assertIsOn().assertIsFocused()
    }

    @Test fun reopeningMapRestoresItsLastStyleAndHonorsTheTvLayout() {
        for (style in listOf(MapMode.EDGE, MapMode.TRACK, MapMode.PIT)) {
            assertEquals(MapMode.OFF, style.toggledVisibility(null, trackOnly = false))
            assertEquals(style, MapMode.OFF.toggledVisibility(style, trackOnly = false))
            assertEquals(MapMode.TRACK, MapMode.OFF.toggledVisibility(style, trackOnly = true))
        }
        assertEquals(MapMode.TRACK, MapMode.OFF.toggledVisibility(null, trackOnly = false))
    }

    @Test fun feedbackRestartsAndSettlesAfterRepeatedActivation() {
        lateinit var feedback: ControlFeedback
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalReduceMotion provides false) {
                val control = checkNotNull(rememberControlFeedback())
                SideEffect { feedback = control }
            }
        }
        rule.runOnIdle { feedback.acknowledge() }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle {
            assertTrue(feedback.progress > 0f && feedback.progress < 1f)
            feedback.acknowledge()
            assertEquals(0f, feedback.progress, 0f)
        }
        rule.mainClock.advanceTimeBy(CONTROL_FEEDBACK_MS + 48L)
        rule.runOnIdle { assertEquals(1f, feedback.progress, 0f) }
    }

    @Test fun reduceMotionSkipsTheAnimation() {
        var feedback: ControlFeedback? = null
        rule.setContent {
            CompositionLocalProvider(LocalReduceMotion provides true) {
                val control = rememberControlFeedback()
                SideEffect { feedback = control }
            }
        }
        rule.runOnIdle { assertNull(feedback) }
    }

    @Test fun appearanceIsPersistedWithoutRecreatingTheActivity() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Settings(context)
        val before = settings.appearance
        try {
            settings.updateAppearance(AppAppearance.LIGHT)
            assertEquals(AppAppearance.LIGHT, Settings(context).appearance)
            settings.updateAppearance(AppAppearance.DARK)
            assertEquals(AppAppearance.DARK, Settings(context).appearance)
        } finally {
            settings.updateAppearance(before)
        }
    }
}
