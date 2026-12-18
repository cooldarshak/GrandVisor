package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalTestApi::class)
class BrowseNavigationTest {
    @get:Rule val rule = createComposeRule()

    private val tabs = listOf(
        "Home" to Screen.Home,
        "Calendar" to Screen.Calendar,
        "Archive" to Screen.Archive,
        "Settings" to Screen.Settings,
    )

    private fun tab(label: String) = rule.onNode(
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab) and hasText(label),
    )

    @Test
    @Config(qualifiers = "w360dp-h780dp-port")
    fun dockStaysVisibleWhenSwitchingTabsAndOpeningSearch() = withBrowse(AppAppearance.LIGHT) { app ->
        for ((label, screen) in tabs.drop(1)) {
            tab(label).performTouchInput { click() }
            rule.runOnIdle { assertEquals(screen, app.backStack.last()) }
            tab(label).assertIsSelected()
            tabs.forEach { (destination, _) -> tab(destination).assertIsDisplayed() }
        }
        tab("Home").performTouchInput { click() }
        rule.runOnIdle {
            assertEquals(listOf(Screen.Home), app.backStack.toList())
            app.open(Screen.Search)
        }
        tab("Home").assertIsDisplayed().assertIsSelected().performTouchInput { click() }
        rule.runOnIdle { assertEquals(listOf(Screen.Home), app.backStack.toList()) }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television")
    fun dpadKeepsFocusOnTheDockWhileChangingTabs() = withBrowse(AppAppearance.DARK, television = true) { app ->
        rule.onNodeWithContentDescription("Search catalogue").assertIsFocused()
        tab("Home").performSemanticsAction(SemanticsActions.RequestFocus)
        for ((label, screen) in tabs.drop(1)) {
            rule.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            tab(label).assertIsFocused()
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.runOnIdle { assertEquals(screen, app.backStack.last()) }
            tab(label).assertIsFocused().assertIsSelected()
        }
        for ((label, _) in tabs.dropLast(1).asReversed()) {
            rule.onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
            tab(label).assertIsFocused()
        }
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        tab("Home").assertIsFocused().assertIsSelected()
        rule.runOnIdle { assertEquals(listOf(Screen.Home), app.backStack.toList()) }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television")
    fun remoteReachesTheLastThemeAndReturnsToDefault() = withBrowse(AppAppearance.DARK, television = true) { app ->
        val initial = app.settings.style
        try {
            tab("Settings").performSemanticsAction(SemanticsActions.RequestFocus)
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.onNodeWithText("Appearance").performSemanticsAction(SemanticsActions.RequestFocus)
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            for (style in AppStyle.entries) {
                rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
                rule.onNodeWithText(style.label).assertIsFocused().assertIsDisplayed()
            }
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.onNodeWithText("Risograph Print").assertIsFocused().assertIsSelected()
            for (style in AppStyle.entries.dropLast(1).asReversed()) {
                rule.onRoot().performKeyInput { pressKey(Key.DirectionUp) }
                rule.onNodeWithText(style.label).assertIsFocused()
            }
            rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.onNodeWithText("Default").assertIsFocused().assertIsSelected()
        } finally {
            rule.runOnIdle { app.settings.updateStyle(initial) }
        }
    }

    private fun withBrowse(appearance: AppAppearance, television: Boolean = false, test: (AppState) -> Unit) {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, television)
        val context = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.POWER_SERVICE) null else super.getSystemService(name)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = AppState(context, scope, "GrandVisorNavigationTest", "0") {}
        try {
            rule.setContent { AppTheme(appearance, app.settings.style) { Browse(app) } }
            test(app)
        } finally {
            app.close()
            scope.cancel()
        }
    }
}
