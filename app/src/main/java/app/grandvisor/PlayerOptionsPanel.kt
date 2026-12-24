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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

/** A background accessibility service may run without touch exploration.
 * Use a platform dialog for exploration, unknown accessibility state,
 * phone keyboard navigation and routes with independent top surfaces. */
internal enum class PickerHostReason {
    VIEWER_TOUCH, VIEWER_TV, TV, KEYBOARD, ACCESSIBILITY_UNKNOWN, TOUCH_EXPLORATION, NOT_WATCHING,
    LIVE, DIFFERENT_SESSION, NO_LOCAL_SCENE, ALTERNATE_OUTPUT, RAW_HUD, CLEAR_SURFACE
}

internal fun pickerHostReason(
    watching: Boolean, live: Boolean, sameSession: Boolean, localScene: Boolean, ordinaryViewer: Boolean,
    tv: Boolean, touch: Boolean, touchExploration: Boolean?, topmostHud: Boolean, clearSurface: Boolean,
    inlineTv: Boolean = false,
): PickerHostReason = when {
    tv && inlineTv && watching && !live && sameSession && localScene && ordinaryViewer &&
        touchExploration == false && !topmostHud && !clearSurface -> PickerHostReason.VIEWER_TV
    tv -> PickerHostReason.TV
    !touch -> PickerHostReason.KEYBOARD
    touchExploration == null -> PickerHostReason.ACCESSIBILITY_UNKNOWN
    touchExploration -> PickerHostReason.TOUCH_EXPLORATION
    !watching -> PickerHostReason.NOT_WATCHING
    live -> PickerHostReason.LIVE
    !sameSession -> PickerHostReason.DIFFERENT_SESSION
    !localScene -> PickerHostReason.NO_LOCAL_SCENE
    !ordinaryViewer -> PickerHostReason.ALTERNATE_OUTPUT
    topmostHud -> PickerHostReason.RAW_HUD
    clearSurface -> PickerHostReason.CLEAR_SURFACE
    else -> PickerHostReason.VIEWER_TOUCH
}

@Composable
internal fun rememberInlinePicker(app: AppState, sheet: FeedPicker, watching: Boolean): Boolean {
    val context = LocalContext.current
    val service = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var exploring by remember(service) { mutableStateOf(service?.isTouchExplorationEnabled) }
    if (service != null) DisposableEffect(service) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { exploring = it }
        service.addTouchExplorationStateChangeListener(listener)
        exploring = service.isTouchExplorationEnabled
        onDispose { service.removeTouchExplorationStateChangeListener(listener) }
    }
    // A keyboard or TalkBack enabled mid-edit hands focus to the system dialog.
    // Never recreate the original panel if a subsequent event returns to touch.
    var pinned by remember(sheet) { mutableStateOf<PickerHostReason?>(null) }
    val touch = LocalInputModeManager.current.inputMode == InputMode.Touch
    val reason = pinned ?: pickerHostReason(
        watching, sheet.live, app.tiles.any { it.contentId == sheet.contentId }, app.singleDecoderSceneActive,
        app.ordinaryNativeHud && !app.castControllerOnly, app.isTv, touch, exploring,
        app.settings.planJSelection.vector?.raw == true || OverlayAtlasExperiment.rawSurface,
        app.settings.clearSceneSurfaceExperiment,
        inlineTv = app.inlineTvLayout && app.tiles.all { it.feed.sourceStream.licenseUrl == null },
    )
    val inline = reason == PickerHostReason.VIEWER_TOUCH || reason == PickerHostReason.VIEWER_TV
    if (!inline && pinned == null) androidx.compose.runtime.SideEffect { pinned = reason }
    if (remember(sheet, reason) { DiagnosticLogs.recording }) {
        DisposableEffect(sheet, reason) {
            val host = if (inline) "VIEWER_WINDOW" else "PLATFORM_DIALOG"
            DiagnosticLogs.append(context, "A401_PICKER_HOST host=$host contentId=${sheet.contentId} openedNs=${System.nanoTime()}" +
                " reason=$reason touch=$touch accessibilityEnabled=${service?.isEnabled} touchExploration=$exploring")
            onDispose { }
        }
    }
    return inline
}

/** Panels can share the viewer window when their overlays and input allow it. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun PlayerOptionsPanel(
    onDismiss: () -> Unit,
    watching: Boolean = true,
    preferredWidth: Dp? = null,
    inlinePicker: Boolean = false,
    tvTrace: TvNavigationTrace? = null,
    tvRoute: String = "panel",
    inlinePanelTitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (inlinePicker || inlinePanelTitle != null) {
        // Keep modal drawing and input in the viewer's ViewRoot.
        BackHandler(onBack = onDismiss)
        Box(Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = .32f))
            .semantics { dialog(); paneTitle = inlinePanelTitle ?: "Choose feeds" }
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup()) {
            OptionsPanelContent(onDismiss, preferredWidth, content)
        }
    } else {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            if (window != null && tvTrace != null) DisposableEffect(window, tvTrace, tvRoute) {
                val restore = tvTrace.observeWindow(window, tvRoute)
                onDispose(restore)
            }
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
