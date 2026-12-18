package app.grandvisor

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlanA31PickerInputTest {
    @get:Rule val rule = createComposeRule()

    @Test fun cancelledGestureRetainsItsDownEventWithoutInventingAnActivation() {
        var cancelled: PlanA31PickerInput.Touch? = null
        val input = PlanA31PickerInput { cancelled = it }
        var activations = 0
        rule.setContent {
            AppTheme {
                PrimaryButton("Add feed",modifier = input.observe(Modifier)) { activations++ }
            }
        }
        rule.onNodeWithText("Add feed").performTouchInput {
            down(center)
            cancel()
        }
        rule.runOnIdle {
            assertNull(checkNotNull(cancelled).upUptimeMs)
            assertEquals(0,activations)
            assertNull(input.take(System.nanoTime()))
        }
    }

    @Test fun pointerReceiptBelongsToTheButtonThatAcceptedTheGesture() {
        val input = PlanA31PickerInput()
        var receipt: PlanA31PickerInput.Touch? = null
        rule.setContent {
            AppTheme {
                PrimaryButton("Add feed", modifier = input.observe(Modifier)) {
                    receipt = input.take(System.nanoTime())
                }
            }
        }
        val button = rule.onNodeWithText("Add feed")
        button.performTouchInput {
            down(center)
            advanceEventTime(90L)
            up()
        }
        rule.runOnIdle {
            assertNotNull(receipt)
            val touch = checkNotNull(receipt)
            assertEquals(90L,checkNotNull(touch.upUptimeMs)-touch.downUptimeMs)
            assertTrue(touch.downDispatchNs <= checkNotNull(touch.upDispatchNs))
        }
        button.performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.runOnIdle { assertNull(receipt) }
    }
}
