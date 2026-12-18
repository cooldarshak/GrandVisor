package app.grandvisor

import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import org.junit.Assert.assertEquals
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

    @Test fun compactControlsNavigateAndActivateWithTheRemote() {
        val play = FocusRequester()
        val actions = mutableListOf<String>()
        rule.setContent {
            AppTheme(AppAppearance.LIGHT) {
                Row {
                    PlaybackControl("Pause", Modifier.focusRequester(play), icon = Icons.Rounded.Pause) { actions += "pause" }
                    PlaybackControl("Video quality 1080p", value = "1080p") { actions += "quality" }
                    PlaybackControl("Closed captions off", icon = Icons.Rounded.ClosedCaption) { actions += "captions" }
                    PlaybackControl("Audio", icon = Icons.Rounded.VolumeUp) { actions += "audio" }
                }
            }
        }
        rule.runOnIdle { play.requestFocus() }
        for (label in listOf("Video quality 1080p", "Closed captions off", "Audio")) {
            rule.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            rule.onNodeWithContentDescription(label).assertIsFocused()
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        }
        rule.runOnIdle { assertEquals(listOf("quality", "captions", "audio"), actions) }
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
