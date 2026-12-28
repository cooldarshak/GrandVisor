package app.grandvisor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal val F1PresetModes = listOf(LayoutMode.F1_STACK, LayoutMode.F1_WRAP_FOUR,
    LayoutMode.F1_WRAP_SEVEN, LayoutMode.F1_DOUBLE_SEVEN, LayoutMode.F1_GRID_FOUR, LayoutMode.F1_MAP_GRID,
    LayoutMode.F1_MAP_WRAP, LayoutMode.F1_MAP_COLUMNS)

internal fun layoutHint(mode: LayoutMode) = when (mode) {
    LayoutMode.F1_MAP_WRAP -> "The fifth onboard opens a row below the main feed. The map floats over the F1 TV logo."
    LayoutMode.F1_MAP_COLUMNS -> "The fifth onboard splits the side strip into two columns. The map floats over the F1 TV logo."
    LayoutMode.F1_STACK -> "Main feed, vertical onboard strip and optional map slot. Designed for 4 feeds."
    LayoutMode.F1_WRAP_FOUR -> "Main feed with onboards at the right and below. Designed for 5 feeds."
    LayoutMode.F1_WRAP_SEVEN -> "Main feed, tall side strip and bottom row. Designed for 8 feeds."
    LayoutMode.F1_DOUBLE_SEVEN -> "Main feed, two-column side grid and bottom row. Designed for 8 feeds."
    LayoutMode.F1_GRID_FOUR -> "Main feed and two-column side grid. Designed for 5 feeds."
    LayoutMode.F1_MAP_GRID -> "Main feed and side grid with an optional map slot. Designed for 4 feeds."
    LayoutMode.TV -> "Broadcast-style layout with an optional timing sidebar."
    LayoutMode.GRID -> "Fit all feeds in a balanced grid."
    LayoutMode.FEATURED -> "Large main feed and smaller secondary feeds."
    LayoutMode.CUSTOM -> "Restore your saved arrangement for this screen orientation."
    else -> mode.label
}

/** Keep player controls cheap to mount. A tooltip popup is composed only
 * after hover, touch long-press or remote focus, not for every idle action.
 * Short taps remain owned by the original clickable/focusable control. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerHint(message: String, content: @Composable (Modifier) -> Unit) {
    val tv = rememberControlTv()
    var focused by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf(false) }
    var passiveVisible by remember(message, focused, hovered) { mutableStateOf(false) }
    var touchVisible by remember(message) { mutableStateOf(false) }
    var touchGeneration by remember { mutableIntStateOf(0) }
    // Idle chrome has no pending tooltip timers. Leaving a target cancels its
    // pending hint and resets visibility in the same composition.
    if (focused || hovered) LaunchedEffect(focused, hovered, message) {
        delay(if (focused) 850L else 500L)
        passiveVisible = true
    }
    if (touchVisible) LaunchedEffect(touchGeneration, message) {
        delay(1500)
        touchVisible = false
    }
    val pointer = Modifier.pointerInput(message) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                when (event.type) {
                    PointerEventType.Enter -> if (event.changes.any { it.type == PointerType.Mouse || it.type == PointerType.Stylus }) hovered = true
                    PointerEventType.Exit -> hovered = false
                }
            }
        }
    }.pointerInput(message) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type != PointerType.Touch && down.type != PointerType.Stylus) return@awaitEachGesture
            // A completed/cancelled ordinary gesture must never show a hint.
            val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation(PointerEventPass.Initial)
                true
            }
            if (ended == null) {
                touchVisible = true
                touchGeneration++
                // Consume the long-press release, not the ordinary short tap.
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }
    Box {
        content(pointer.then(if (tv) Modifier.onFocusChanged { focused = it.isFocused || it.hasFocus } else Modifier))
        if (passiveVisible || touchVisible) {
            Popup(
                popupPositionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                onDismissRequest = { passiveVisible = false; touchVisible = false },
                properties = PopupProperties(focusable = false),
            ) {
                Surface(color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shape = RoundedCornerShape(4.dp)) {
                    Text(message, style = Type.footnote.copy(color = MaterialTheme.colorScheme.inverseOnSurface),
                        modifier = Modifier.widthIn(max = 240.dp).padding(horizontal = 8.dp, vertical = 6.dp))
                }
            }
        }
    }
}

@Composable
internal fun LayoutPreview(mode: LayoutMode, n: Int, portrait: Boolean, tower: Boolean,
                           map: Boolean, chosen: Boolean, modifier: Modifier = Modifier) {
    val previewW = if (portrait) 540f else 960f
    val previewH = if (portrait) 960f else 540f
    val plan = remember(mode, n, portrait, tower, map) {
        if (mode.isF1Style) Layouts.withF1Panels(mode, n.coerceAtLeast(1), previewW, previewH,
            tower, map, previewW * 0.22f, previewW * 0.15f)
        else if (mode == LayoutMode.TV) Layouts.withCombinedOverlays(mode, n.coerceAtLeast(1), previewW, previewH,
            OverlayLayoutMode.DOCKED, previewW * 0.24f, previewW * 0.15f,
            towerVisible = tower, mapVisible = map)
        else {
            val empty = Area(0f, 0f, 0f, 0f)
            val base = if (tower && !portrait) Layouts.withSnapTower(mode, n.coerceAtLeast(1),
                previewW, previewH, previewW * 0.24f, previewW * 0.15f)
            else CombinedOverlayPlan(Layouts.place(mode, n.coerceAtLeast(1), previewW, previewH),
                Area(0f, 0f, previewW, previewH), empty, empty, empty, false)
            base.copy(map = if (map) base.slots.firstOrNull()?.let(Layouts::logoMapOver) ?: empty else empty)
        }
    }
    val edge = if (chosen) UiInk.selection else UiInk.tertiary
    val surface = UiInk.surfaceHigh
    val primary = if (chosen) UiInk.selection.copy(alpha = 0.28f) else UiInk.surfaceLow
    val overlay = UiInk.surface
    Canvas(modifier) {
        val scale = minOf(size.width / previewW, size.height / previewH)
        val ox = (size.width - previewW * scale) / 2f
        val oy = (size.height - previewH * scale) / 2f
        fun panel(area: Area, color: Color) {
            if (area.w <= 0f || area.h <= 0f) return
            val top = Offset(ox + area.x * scale + 1f, oy + area.y * scale + 1f)
            val extent = Size((area.w * scale - 2f).coerceAtLeast(0f),
                (area.h * scale - 2f).coerceAtLeast(0f))
            drawRoundRect(color, top, extent, CornerRadius(3f))
            drawRoundRect(edge, top, extent, CornerRadius(3f), style = Stroke(1f))
        }
        plan.slots.forEachIndexed { index, slot ->
            panel(Area(slot.x, slot.y, slot.w, slot.h), if (index == 0) primary else surface)
        }
        if (tower) panel(plan.tower, overlay)
        if (map) panel(plan.map, overlay)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun F1PresetGallery(app: AppState) {
    Text("F1 style", style = UiType.title2)
    Text("Choose an arrangement. Your current feeds, map and tower visibility are preserved.",
        style = UiType.footnote, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        F1PresetModes.forEach { mode ->
            val chosen = app.layoutMode == mode
            val preferred = when (mode) {
                LayoutMode.F1_STACK, LayoutMode.F1_MAP_GRID -> 4
                LayoutMode.F1_WRAP_FOUR, LayoutMode.F1_GRID_FOUR -> 5
                else -> 8
            }
            PlayerHint(layoutHint(mode)) { hint ->
                Column(Modifier.then(hint).width(148.dp)
                    .semantics { role = Role.RadioButton; selected = chosen }
                    .pressable(selection = true, feedbackRadius = 14.dp) { app.chooseLayout(mode); app.layoutSheetOpen = false }
                    .clip(controlShape(14.dp))
                    .background(if (chosen) UiInk.selectedSurface else UiInk.surfaceLow).finish(14.dp)
                    .border(1.dp, if (chosen) UiInk.selection else UiInk.outline,
                        controlShape(14.dp)).padding(10.dp)) {
                    LayoutPreview(mode, preferred, app.canvasSize.second >= app.canvasSize.first,
                        app.towerOpen, app.mapMode == MapMode.TRACK, chosen, Modifier.fillMaxWidth().height(70.dp))
                    Text(mode.label, style = UiType.subhead.copy(color = UiInk.primary),
                        modifier = Modifier.padding(top = 8.dp))
                    Text(if (mode.adaptiveRail) "Expands at 5 onboards" else "Suggested: $preferred feeds", style = UiType.caption)
                }
            }
        }
    }
}

@Composable
internal fun PlayerSheetTabs(options: List<String>, selected: String, onSelect: (String) -> Unit,
                             focus: androidx.compose.ui.focus.FocusRequester? = null,
                             tvNavigation: Boolean = false,
                             trace: TvNavigationTrace? = null,
                             focusPanel: String = "Layout") {
    Segments(options, selected, { it }, Modifier.fillMaxWidth()
        .horizontalScroll(rememberScrollState()).padding(vertical = 12.dp),
        focus = focus, tvNavigation = tvNavigation, trace = trace, focusPanel = focusPanel, onPick = onSelect)
}

@Composable
internal fun PlayerSecondaryButton(text: String, onClick: () -> Unit) {
    val explanation = when (text) {
        "Load" -> "Load this saved layout"
        "Save" -> "Save the current feed arrangement"
        "Delete" -> "Delete this saved layout"
        "Rename" -> "Rename this saved layout"
        else -> text
    }
    PlayerHint(explanation) { hint -> SecondaryButton(text, modifier = hint, onClick = onClick) }
}

@Composable
internal fun PlayerSwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    PlayerSwitchRow(label, checked, Modifier, onChange)
}

@Composable
internal fun PlayerSwitchRow(label: String, checked: Boolean, modifier: Modifier, onChange: (Boolean) -> Unit) {
    PlayerHint(label) { hint -> SwitchRow(label, checked, modifier.then(hint), onChange) }
}
