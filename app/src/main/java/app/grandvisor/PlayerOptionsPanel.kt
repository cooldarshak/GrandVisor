package app.grandvisor

import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Only a touch-only, local replay can share the viewer window. Keep a platform focus
 * boundary for remotes, assistive services and any independent topmost HUD surface. */
internal fun inlinePickerEligible(localReplay: Boolean, tv: Boolean, touch: Boolean,
    assistiveService: Boolean, topmostHud: Boolean): Boolean =
    localReplay && !tv && touch && !assistiveService && !topmostHud

@Composable
internal fun rememberInlinePicker(app: AppState, sheet: FeedPicker): Boolean {
    val context = LocalContext.current
    val service = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
        ?: return false
    var accessible by remember(service) { mutableStateOf(service.isEnabled) }
    DisposableEffect(service) {
        val listener = AccessibilityManager.AccessibilityStateChangeListener { accessible = it }
        service.addAccessibilityStateChangeListener(listener)
        accessible = service.isEnabled
        onDispose { service.removeAccessibilityStateChangeListener(listener) }
    }
    // After a transition to platform focus, keep the dialog until dismissal so that
    // a touch following a keyboard event cannot recreate it or lose a pending gesture.
    var platformFocus by remember(sheet) { mutableStateOf(false) }
    val eligible = inlinePickerEligible(
        localReplay = !sheet.live && app.singleDecoderSceneActive && app.ordinaryNativeHud &&
            !app.settings.clearSceneSurfaceExperiment && !app.castControllerOnly &&
            app.tiles.any { it.contentId == sheet.contentId },
        tv = app.isTv,
        touch = LocalInputModeManager.current.inputMode == InputMode.Touch,
        assistiveService = accessible,
        topmostHud = app.settings.planJSelection.vector?.raw == true || OverlayAtlasExperiment.rawSurface,
    )
    if (!eligible) androidx.compose.runtime.SideEffect { platformFocus = true }
    return eligible && !platformFocus
}

/** Keep the existing D-pad modal for all panels except the local touch camera picker. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun PlayerOptionsPanel(
    onDismiss: () -> Unit,
    watching: Boolean = true,
    preferredWidth: Dp? = null,
    inlinePicker: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (inlinePicker) {
        // A separate dialog creates and destroys another ViewRoot and BufferQueue on
        // every Apply. Keep touch dismissal and drawing in the existing player window.
        BackHandler(onBack = onDismiss)
        Box(Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = .32f))
            .semantics { dialog(); paneTitle = "Choose feeds" }
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup()) {
            OptionsPanelContent(onDismiss, preferredWidth, content)
        }
    } else {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            KeepSystemBarsHidden(watching)
            Box(Modifier.fillMaxSize()) { OptionsPanelContent(onDismiss, preferredWidth, content) }
        }
    }
}

@Composable
private fun OptionsPanelContent(onDismiss: () -> Unit, preferredWidth: Dp?,
    content: @Composable ColumnScope.() -> Unit) {
    // Cover the whole activity, including the safe-padding gaps. The Surface consumes
    // panel taps. Only the backdrop is allowed to dismiss and it never taps the video.
    Box(Modifier.fillMaxSize().pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
        val defaultWidth = if (maxWidth >= 650.dp) (maxWidth * 0.46f).coerceIn(310.dp, 460.dp)
            else maxWidth.coerceAtMost(380.dp)
        val panelWidth = (preferredWidth ?: defaultWidth).coerceAtMost(maxWidth)
        Surface(
            modifier = Modifier.align(Alignment.CenterEnd).widthIn(max = panelWidth)
                .fillMaxWidth().fillMaxHeight(),
            shape = controlShape(22.dp),
            color = UiInk.surface, contentColor = UiInk.primary,
        ) {
            androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().panelFinish(22.dp), content = content)
        }
    }
}
