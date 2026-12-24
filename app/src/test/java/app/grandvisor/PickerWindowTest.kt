package app.grandvisor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PickerWindowTest {
    @get:Rule val rule = createComposeRule()

    @Test fun onlyEligibleLocalTouchAndTvReplaysCanShareTheViewerWindow() {
        fun reason(watching: Boolean = true, live: Boolean = false, sameSession: Boolean = true,
            localScene: Boolean = true, ordinaryViewer: Boolean = true, tv: Boolean = false,
            touch: Boolean = true, exploring: Boolean? = false, raw: Boolean = false,
            clearSurface: Boolean = false, inlineTv: Boolean = false) = pickerHostReason(watching, live,
                sameSession, localScene, ordinaryViewer, tv, touch, exploring, raw, clearSurface, inlineTv)
        assertEquals(PickerHostReason.VIEWER_TOUCH, reason())
        assertEquals(PickerHostReason.TV, reason(tv = true))
        assertEquals(PickerHostReason.VIEWER_TV, reason(tv = true, touch = false, inlineTv = true))
        assertEquals(PickerHostReason.TV, reason(tv = true, inlineTv = true, live = true))
        assertEquals(PickerHostReason.TV, reason(tv = true, inlineTv = true, exploring = true))
        assertEquals(PickerHostReason.TV, reason(tv = true, inlineTv = true, exploring = null))
        assertEquals(PickerHostReason.TV, reason(tv = true, inlineTv = true, clearSurface = true))
        assertEquals(PickerHostReason.KEYBOARD, reason(touch = false))
        assertEquals(PickerHostReason.ACCESSIBILITY_UNKNOWN, reason(exploring = null))
        assertEquals(PickerHostReason.TOUCH_EXPLORATION, reason(exploring = true))
        assertEquals(PickerHostReason.NOT_WATCHING, reason(watching = false))
        assertEquals(PickerHostReason.LIVE, reason(live = true))
        assertEquals(PickerHostReason.DIFFERENT_SESSION, reason(sameSession = false))
        assertEquals(PickerHostReason.NO_LOCAL_SCENE, reason(localScene = false))
        assertEquals(PickerHostReason.ALTERNATE_OUTPUT, reason(ordinaryViewer = false))
        assertEquals(PickerHostReason.RAW_HUD, reason(raw = true))
        assertEquals(PickerHostReason.CLEAR_SURFACE, reason(clearSurface = true))
    }

    @Test fun backdropClosesOnlyThePickerAndPanelPressesStayInside() {
        var dismissed = 0
        var playerTaps = 0
        var applied = 0
        rule.setContent {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().clickable { playerTaps++ })
                PlayerOptionsPanel(onDismiss = { dismissed++ }, preferredWidth = 120.dp, inlinePicker = true) {
                    Text("Apply", modifier = Modifier.pressable(scaleTo = 1f) { applied++ })
                }
            }
        }
        rule.onNodeWithText("Apply").performClick()
        rule.onRoot().performTouchInput { click(Offset(width - 40f, centerY)) }
        rule.runOnIdle {
            assertEquals(1, applied)
            assertEquals(0, dismissed)
            assertEquals(0, playerTaps)
        }
        rule.onRoot().performTouchInput { click(Offset(4f, centerY)) }
        rule.runOnIdle {
            assertEquals(1, dismissed)
            assertEquals(0, playerTaps)
        }
    }

    @Test fun intentStartsOncePerPressAndCancelsOnlyForAnAbortedGesture() = runBlocking {
        val notifications = mutableListOf<Boolean>()
        val source = PressIntentSource { notifications += it }
        val first = PressInteraction.Press(Offset.Zero)
        source.emit(FocusInteraction.Focus())
        source.emit(first)
        source.emit(PressInteraction.Release(first))
        assertEquals(listOf(true), notifications)
        val second = PressInteraction.Press(Offset.Zero)
        assertTrue(source.tryEmit(second))
        assertTrue(source.tryEmit(PressInteraction.Cancel(second)))
        assertEquals(listOf(true, true, false), notifications)
    }
}
