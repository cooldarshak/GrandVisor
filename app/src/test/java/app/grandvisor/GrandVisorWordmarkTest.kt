package app.grandvisor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GrandVisorWordmarkTest {
    @get:Rule val rule = createComposeRule()

    @Test
    @Config(sdk = [36], qualifiers = "w360dp-h800dp-port")
    fun lightPhoneShowsFullBrand() {
        rule.setContent { AppTheme(AppAppearance.LIGHT) { GrandVisorWordmark(fullLogo = true) } }
        rule.onNodeWithContentDescription("GrandVisor Multiview").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w960dp-h540dp-land-television")
    fun darkTelevisionShowsFullBrand() {
        rule.setContent { AppTheme(AppAppearance.DARK) { GrandVisorWordmark(fullLogo = true) } }
        rule.onNodeWithContentDescription("GrandVisor Multiview").assertIsDisplayed()
    }

    @Test fun wordmarkRemainsReadableAndSeparateFromActionsOnNarrowHomeHeader() {
        rule.setContent {
            AppTheme {
                Box(Modifier.width(320.dp)) {
                    TopBar(title = "GrandVisor Multiview", fill = { 0f }, titleIn = { 0f },
                        brandTitle = true, trailing = {
                            Row {
                                GlyphButton(Icons.Rounded.CalendarMonth, "Calendar") {}
                                GlyphButton(Icons.Rounded.Cast, "Casting") {}
                                GlyphButton(Icons.Rounded.Settings, "Settings") {}
                            }
                        })
                }
            }
        }
        val wordmark = rule.onNodeWithContentDescription("GrandVisor").fetchSemanticsNode().boundsInRoot
        val calendar = rule.onNodeWithContentDescription("Calendar").fetchSemanticsNode().boundsInRoot
        assertTrue(wordmark.width > 0f && wordmark.height > 0f)
        assertTrue(wordmark.right <= calendar.left)
    }
}
