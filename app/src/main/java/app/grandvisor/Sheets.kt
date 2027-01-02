package app.grandvisor


import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.activity.compose.BackHandler
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val Rounded = RoundedCornerShape(14.dp)

/** What each broadcast feed is, in plain words. */
private fun describe(channel: Channel): Pair<String, String?> = when (channel.title.uppercase()) {
    "F1 LIVE" -> "F1 Live" to "Main broadcast with timing and analysis"
    "INTERNATIONAL" -> "International" to "The world feed, as shown on TV"
    "TRACKER" -> "Driver tracker" to "Every car on a live map"
    "DATA" -> "Data" to "Timing tower and gaps"
    else -> channel.title.lowercase().replaceFirstChar { it.uppercase() } to null
}

// These are event targets, not observable UI state. A recycled lazy row
// must never leave a shortcut pointing at a detached camera.
private class PickerFocus {
    val apply = FocusRequester()
    var returnTo: FocusRequester? = null
    var entered = false
}

/** Broadcast, data and driver feeds in a single D-pad navigable grid. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeedPickerSheet(app: AppState, picker: FeedPicker, inlinePicker: Boolean = false) {
    val fontScale = LocalDensity.current.fontScale
    PlayerOptionsPanel(app::closePicker, watching = app.tiles.isNotEmpty() && !app.browsing,
        preferredWidth = FeedPickerLayoutPolicy.panelWidthDp(fontScale).dp, inlinePicker = inlinePicker,
        tvTrace = app.tvPanelTrace(), tvRoute = "picker") {
        val firstAction = remember { FocusRequester() }
        val focus = remember(picker) { PickerFocus() }
        val tv = app.isTv
        val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
        val canFocus = !inlinePicker || !tv || windowFocused
        if (tv || !inlinePicker &&
                androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard) {
            val unavailable = picker.channels.isNullOrEmpty() || picker.error != null
            LaunchedEffect(picker, unavailable, canFocus) {
                if (canFocus && (!tv || unavailable)) {
                    focus.entered = false
                    firstAction.requestFocus()
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Choose feeds", style = UiType.title2)
                PickerSelectionCount(app, picker)
            }
            GlyphButton(Icons.Rounded.Close, "Close camera picker", Modifier.focusRequester(firstAction),
                onClick = app::closePicker)
        }
        val channels = picker.channels
        val feeds = remember(channels) { channels.orEmpty().sortedBy { it.racingNumber != null } }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val columns = FeedPickerLayoutPolicy.columns(maxWidth.value)
            val tileSize = FeedPickerLayoutPolicy.cardSizeDp(maxWidth.value, fontScale).dp
            val rows = remember(feeds, columns) { feeds.chunked(columns) }
            val spacing = FeedPickerLayoutPolicy.GAP_DP.dp
            val list = rememberLazyListState()
            val enoughRoom = maxHeight >= 160.dp
            Column(Modifier.fillMaxSize()) {
                if (app.tiles.isNotEmpty() && !picker.live && app.settings.previewCameras &&
                    !app.protectedRollingSceneActive && !app.castingActive && enoughRoom)
                    PickerOnboards(app, picker, list, rows)
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(), state = list,
                    contentPadding = PaddingValues(horizontal = FeedPickerLayoutPolicy.SIDE_PADDING_DP.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    item(key = "picker-heading") {
                        Text(picker.title, style = UiType.footnote, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    val note = picker.note ?: when {
                        app.layoutMode == LayoutMode.TILE_TEST -> "Select exactly two feeds from this session."
                        app.singleFeedPlan -> "Your F1 TV plan supports one feed at a time. Multiview requires F1 TV Premium."
                        else -> null
                    }
                    if (note != null) item(key = "picker-help") { Text(note, style = UiType.footnote) }
                    when {
                        picker.error != null -> item(key = "picker-error") {
                            Text(picker.error!!, style = UiType.subhead, modifier = Modifier.padding(vertical = 16.dp))
                        }
                        channels == null -> item(key = "picker-loading") {
                            Text("Loading feeds…", style = UiType.subhead, modifier = Modifier.padding(vertical = 16.dp))
                        }
                        rows.isEmpty() -> item(key = "picker-empty") {
                            Text("No feeds are available for this session.", style = UiType.subhead)
                        }
                        else -> items(rows.size, key = { "feed-row-$it" }) { index ->
                            // Reserve the last empty cell so an odd final tile stays in the left D-pad column.
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Row(
                                    Modifier.width(tileSize * columns + spacing * (columns - 1)),
                                    horizontalArrangement = Arrangement.spacedBy(spacing),
                                ) {
                                    val row = rows[index]
                                    for ((column, channel) in row.withIndex()) {
                                        var cell = Modifier.size(tileSize).tvFocusReceipt(app, "Picker camera")
                                        if (tv && index == 0 && column == 0) {
                                            val entry = remember { FocusRequester() }
                                            var placed by remember(entry) { mutableStateOf(false) }
                                            cell = cell.focusRequester(entry).onPlaced { placed = true }
                                            LaunchedEffect(picker, canFocus, placed, windowFocused) {
                                                if (!canFocus || !placed || focus.entered) return@LaunchedEffect
                                                // An inline panel and a platform dialog acquire their
                                                // focus at different times. Retry after the node attaches.
                                                if (inlinePicker) androidx.compose.runtime.withFrameNanos { }
                                                repeat(3) {
                                                    if (runCatching { entry.requestFocus() }.getOrDefault(false)) {
                                                        focus.entered = true
                                                        return@LaunchedEffect
                                                    }
                                                    androidx.compose.runtime.withFrameNanos { }
                                                }
                                            }
                                        }
                                        if (tv && column == row.lastIndex) {
                                            val edge = remember(channel) { FocusRequester() }
                                            DisposableEffect(edge, focus) {
                                                onDispose { if (focus.returnTo === edge) focus.returnTo = null }
                                            }
                                            cell = cell.focusRequester(edge).onPreviewKeyEvent { event ->
                                                if (event.type != KeyEventType.KeyDown || event.key != Key.DirectionRight ||
                                                    picker.live && app.tiles.isEmpty()) false
                                                else if (app.layoutMode == LayoutMode.TILE_TEST && app.pickedCount(picker) != 2) false
                                                else if (picker.selected.isEmpty() && picker.removing.isEmpty()) false
                                                else focus.apply.requestFocus().also { moved ->
                                                    if (moved) focus.returnTo = edge
                                                }
                                            }
                                        }
                                        PickCard(app, picker, channel, cell)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        PickerActions(app, picker, focus)
    }
}

// Observe selection in the counter and footer, leaving grid composition, row keys,
// pointer input and D-pad focus independent of the overall selection count.
@Composable
private fun PickerSelectionCount(app: AppState, picker: FeedPicker) {
    Text("${app.pickedCount(picker)} of ${app.feedSelectionLimit} selected", style = UiType.caption)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerActions(app: AppState, picker: FeedPicker, focus: PickerFocus) {
    val adds = picker.selected.size
    val drops = picker.removing.size
    val context = LocalContext.current
    val unaccepted: (PlanA31PickerInput.Touch) -> Unit = remember(picker, context) {
        { touch ->
            if (DiagnosticLogs.recording) {
                DiagnosticLogs.append(context, "A31_PICKER_INPUT " + org.json.JSONObject()
                    .put("result", if (touch.upUptimeMs == null) "TOUCH_CANCELLED" else "TOUCH_UP_WITHOUT_HANDLER")
                    .put("contentId", picker.contentId)
                    .put("touchDownUptimeMs", touch.downUptimeMs)
                    .put("touchDownDispatchNs", touch.downDispatchNs)
                    .put("touchUpUptimeMs", touch.upUptimeMs ?: org.json.JSONObject.NULL)
                    .put("touchUpDispatchNs", touch.upDispatchNs ?: org.json.JSONObject.NULL))
            }
        }
    }
    if (picker.live && app.tiles.isEmpty()) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val fromStart = remember(picker, unaccepted) { PlanA31PickerInput(unaccepted) }
            val live = remember(picker, unaccepted) { PlanA31PickerInput(unaccepted) }
            PrimaryButton("From the start", enabled = adds > 0,
                modifier = if (DiagnosticLogs.recording) fromStart.observe(Modifier) else Modifier) {
                app.watchPicked(fromStart = true, input = fromStart)
            }
            PrimaryButton("Watch live", enabled = adds > 0,
                modifier = if (DiagnosticLogs.recording) live.observe(Modifier) else Modifier) {
                app.watchPicked(input = live)
            }
        }
    } else {
        val tileTest = app.layoutMode == LayoutMode.TILE_TEST
        val picked = app.pickedCount(picker)
        val input = remember(picker, unaccepted) { PlanA31PickerInput(unaccepted) }
        val shortcut = if (!app.isTv) Modifier else Modifier.onPreviewKeyEvent { event ->
            event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft &&
                focus.returnTo?.requestFocus() == true
        }
        val applyModifier = shortcut.focusRequester(focus.apply).fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
        PrimaryButton(
            when {
                tileTest && picked == 2 -> "Test these 2 feeds"
                tileTest -> "Choose exactly 2 feeds ($picked/2)"
                adds == 0 && drops == 0 -> "Pick a feed"
                app.tiles.isEmpty() -> if (adds == 1) "Watch 1 feed" else "Watch $adds feeds"
                drops == 0 -> if (adds == 1) "Add 1 feed" else "Add $adds feeds"
                adds == 0 -> if (drops == 1) "Remove 1 feed" else "Remove $drops feeds"
                else -> "Update feeds"
            },
            modifier = if (DiagnosticLogs.recording) input.observe(applyModifier) else applyModifier,
            enabled = if (tileTest) picker.channels != null && picked == 2 else adds > 0 || drops > 0,
            selection = true,
            onClick = { app.watchPicked(input = input) },
        )
    }
}

@Composable
private fun PickCard(app: AppState, picker: FeedPicker, channel: Channel, modifier: Modifier) {
    // One tap changes a snapshot list. Recompose only the affected card.
    val playing by remember(app,picker,channel) {
        derivedStateOf { app.isPlaying(picker.contentId, channel) }
    }
    val dropping by remember(picker,channel) { derivedStateOf { channel in picker.removing } }
    val selected by remember(picker,channel) { derivedStateOf { channel in picker.selected } }
    val picked = selected || (playing && !dropping)
    val (label, description) = remember(channel) {
        val (name, detail) = describe(channel)
        val label = if (channel.racingNumber != null) channel.tla?.takeIf(String::isNotBlank)
            ?: channel.racingNumber.toString()
        else when (name) {
            "International" -> "INT"
            "Driver tracker" -> "Map"
            else -> name
        }
        val description = if (channel.racingNumber != null)
            listOfNotNull(label, channel.driverName ?: channel.title, "Car ${channel.racingNumber}").distinct().joinToString(", ")
        else listOfNotNull(name, detail).joinToString(", ")
        label to description
    }
    val reducedMotion = LocalReduceMotion.current
    val target = if (picked) UiInk.selectedSurface else UiInk.surfaceHigh
    // Remote input keeps its focus ring and activation feedback without a
    // separate colour animation coroutine for every prefetched lazy item.
    val background = if (reducedMotion || app.isTv) null else animateColorAsState(
        target, tween(Motion.PRESS_MS * 2, easing = EaseOut), label = "pick",
    )
    val shape = controlShape(12.dp)
    Box(
        modifier
            .semantics {
                role = Role.Checkbox
                contentDescription = description
                toggleableState = ToggleableState(picked)
                if (dropping) stateDescription = "Will remove"
                else if (playing) stateDescription = "Playing"
            }
            .then(if (app.isTv) Modifier.onFocusChanged {
                app.pickerFocusIntent(picker, channel, it.isFocused)
            } else Modifier)
            .pressable(scaleTo = 1f, selection = true,
                onPressIntent = { app.pickerPressIntent(picker, channel, it) }) { app.togglePick(channel) }
            .clip(shape)
            .drawBehind { drawRect(background?.value ?: target) }.finish(14.dp)
            .border(1.dp, if (picked) UiInk.selection else UiInk.outline, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = UiType.footnote.copy(color = UiInk.primary, fontWeight = FontWeight.SemiBold),
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp).clearAndSetSemantics { })
        if (picked || dropping) {
            Icon(if (dropping) Icons.Rounded.Remove else Icons.Rounded.Check, null, tint = if (picked) UiInk.selection else UiInk.secondary,
                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(13.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TvCastingMenu(app: AppState) {
    val firstAction = remember { androidx.compose.ui.focus.FocusRequester() }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun choose(action: () -> Unit) {
        app.tvCastingMenuOpen = false
        action()
    }
    ModalBottomSheet(
        onDismissRequest = { app.tvCastingMenuOpen = false },
        sheetState = sheetState,
        containerColor = UiInk.background,
    ) {
        androidx.compose.runtime.LaunchedEffect(sheetState.currentValue) {
            if (app.isTv && sheetState.currentValue == androidx.compose.material3.SheetValue.Expanded) {
                firstAction.requestFocus()
            }
        }
        Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Group("TV casting", footer = "GrandVisor TV connects over your local network. Compatible replays use the phone layout and one TV video decoder.") {
                SettingRow("Receive from phone", onClick = { choose(app::openTvReceiver) },
                    modifier = Modifier.focusRequester(firstAction))
                SettingRow("Find a TV", onClick = { choose(app::openCastPicker) })
            }
        }
    }
}

// Settings.

@Composable
private fun Group(title: String, footer: String? = null, content: @Composable () -> Unit) {
    Column(Modifier.widthIn(max = 860.dp).fillMaxWidth()) {
        Text(title, style = UiType.headline.copy(color = UiInk.primary, fontWeight = FontWeight.SemiBold),
            modifier = Modifier.padding(start = 32.dp, end = 20.dp, top = 28.dp, bottom = 12.dp))
        Column(
            Modifier.padding(horizontal = 20.dp).fillMaxWidth()
                .clip(androidx.compose.material3.MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(vertical = 8.dp)
        ) { content() }
        footer?.let {
            Text(it, style = UiType.footnote, modifier = Modifier.padding(start = 36.dp, end = 36.dp, top = 8.dp))
        }
    }
}

@Composable
private fun SettingRow(label: String, value: String? = null, valueColor: Color = UiInk.secondary,
    onClick: (() -> Unit)? = null, modifier: Modifier = Modifier, selected: Boolean = false,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .then(if (onClick != null) Modifier.pressable(scaleTo = 0.99f, selection = trailing != null, feedbackRadius = 18.dp, onClick = onClick) else Modifier)
            .clip(controlShape(18.dp))
            .background(if (selected) UiInk.selectedSurface
                else Color.Transparent)
            .then(if (selected) Modifier.finish(18.dp) else Modifier)
            .heightIn(min = 60.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = UiType.body, modifier = Modifier.weight(1f))
        value?.let { Text(it, style = UiType.body.copy(color = valueColor)) }
        trailing?.invoke()
    }
}

/** Backwards-compatible signature: callers may pass a callback or trailing lambda. */
@Composable
internal fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
    SwitchRow(label, checked, modifier = Modifier, onChange = onChange)

/** Caption sheets may attach their own initial TV FocusRequester without a second focus target. */
@Composable
internal fun SwitchRow(
    label: String, checked: Boolean, modifier: Modifier,
    onChange: (Boolean) -> Unit,
) {
    // A single toggleable focus target, not a clickable row containing a second
    // unlabeled focusable Switch. TalkBack and TCL D-pad both announce one control.
    val feedback = rememberControlFeedback()
    Row(
        modifier.fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .tvFocusRing()
            .controlFeedback(feedback, selection = true, radius = 18.dp)
            .toggleable(value = checked, role = Role.Switch, interactionSource = null, indication = null) {
                feedback?.acknowledge()
                onChange(it)
            }
            .heightIn(min = 60.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = UiType.body, modifier = Modifier.weight(1f))
        if (LocalAppStyle.current != AppStyle.DEFAULT) StyledSwitch(checked)
        else Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.clearAndSetSemantics {},
            colors = SwitchDefaults.colors(
                checkedTrackColor = UiInk.selectedSurface,
                checkedThumbColor = UiInk.selection,
                checkedBorderColor = UiInk.selection,
                uncheckedTrackColor = UiInk.surfaceHigh,
                uncheckedThumbColor = UiInk.secondary,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
internal fun StyleChoices(settings: Settings) {
    AppStyle.entries.forEach { style ->
        ChoiceRow(style.label, settings.style == style) { settings.updateStyle(style) }
    }
}

@Composable
internal fun ChoiceRow(label: String, chosen: Boolean, onClick: () -> Unit) {
    // A selected tint alone is not enough: screen readers and remote users
    // need the same explicit single-select state as segmented Material controls.
    SettingRow(
        label, onClick = onClick, selected = chosen,
        modifier = Modifier.semantics { role = Role.RadioButton; selected = chosen },
    ) {
        if (chosen) {
            Box(Modifier.size(26.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .background(UiInk.selectedSurface), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Check, null, tint = UiInk.selection, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** Keep category navigation separate from playback state. Headers stay mounted
 * while their content is expanded, preserving the remote's focus target. */
@Composable
private fun SettingsSection(
    title: String, summary: String, icon: ImageVector, expanded: Boolean,
    onExpand: () -> Unit, content: @Composable () -> Unit,
) {
    Column(Modifier.widthIn(max = 860.dp).fillMaxWidth()
        .padding(horizontal = 20.dp, vertical = 5.dp)
        .clip(controlShape(18.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(
            Modifier.fillMaxWidth().padding(4.dp)
                .pressable(scaleTo = 0.99f, onClick = onExpand)
                .semantics { role = Role.Button; stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .clip(controlShape(14.dp))
                .background(if (expanded) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.44f)
                    else Color.Transparent)
                .then(if (LocalAppStyle.current.cornerLimit != null) Modifier.finish(14.dp) else Modifier)
                .heightIn(min = 76.dp).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                .background(UiInk.surfaceHigh), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = UiInk.primary, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = UiType.headline.copy(color = UiInk.primary, fontWeight = FontWeight.SemiBold))
                Text(summary, style = UiType.footnote)
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                null, tint = UiInk.secondary, modifier = Modifier.size(24.dp))
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun PlanVOverlayControls(app:AppState) {
    var detailed by remember { mutableStateOf(false) }
    var endurance by remember { mutableStateOf(4) }
    SwitchRow("Detailed overlay comparison sampling",detailed){detailed=it}
    SettingRow("Compare map and tower CPU",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(detailed=detailed))})
    SettingsHint("Start with one audible replay feed at 1x or 1.5x. Runs four counterbalanced 120-second windows per overlay setting at 1, 4 and 8 feeds, with 10 seconds of warmup before each. Each completed window is saved locally.")
    SettingsDropdown("Endurance feed count",listOf(1,4,8),endurance,{it.toString()},{endurance=it})
    SettingRow("Run 10-minute overlay endurance",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(endurance,detailed))})
    var observerFeeds by remember { mutableStateOf(4) }
    SettingsDropdown("A2 observer feed count",listOf(1,4,8),observerFeeds,{it.toString()},{observerFeeds=it})
    SettingRow("Compare diagnostic overhead (A2/A3 A/A)",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(observerFeeds=observerFeeds))})
    SettingsHint("Six matched 120-second replay windows with lean/detailed sampling in balanced order. Keep the same layout, map/tower, quality and network. Reports internal observer cost, not physical display qualification.")
    SettingRow("Compare shared vs separate HUD surfaces (A3)",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(rendererFeeds=observerFeeds,rendererPair=A2RendererPair.SHARED_HUD_SURFACE))})
    SettingRow("Compare atlas only (A2)",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(rendererFeeds=observerFeeds,rendererPair=A2RendererPair.ATLAS))})
    SettingRow("Compare tower row offscreen (A2)",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(rendererFeeds=observerFeeds,rendererPair=A2RendererPair.ROW_OFFSCREEN))})
    SettingRow("Compare fine tower sprites (A2)",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(rendererFeeds=observerFeeds,rendererPair=A2RendererPair.FINE_TOWER))})
    SettingRow("Compare instancing on atlas (A2)",onClick={PlanRProductionBenchmark.startOverlayComparison(app,PlanVOverlayConfig(rendererFeeds=observerFeeds,rendererPair=A2RendererPair.INSTANCING))})
    SettingsHint("Enable Track map. Each independent renderer feature test uses six matched 120-second windows at the selected A2 feed count. Run atlas first; only use the second test after atlas passes physical qualification. Renderer changes are temporary.")

}

@Composable
private fun PlanVTransportControls(app: AppState) {
    var confirm by remember { mutableStateOf(false) }
    var bodyIdentity by remember { mutableStateOf(false) }
    var reference by remember { mutableStateOf(PlanVTransportArm.OKHTTP_H2) }
    var candidate by remember { mutableStateOf(PlanVTransportArm.CRONET_H3) }
    var pipeline by remember { mutableStateOf(PlanRProductionProfile.STANDARD) }
    SwitchRow("Confirm a pair of transports",confirm){confirm=it}
    if(confirm){
        SettingsDropdown("Reference transport",PlanVTransportArm.entries.toList(),reference,{it.name},{reference=it})
        SettingsDropdown("Candidate transport",PlanVTransportArm.entries.toList(),candidate,{it.name},{candidate=it})
    }
    SettingsDropdown("Fixed comparison pipeline",listOf(PlanRProductionProfile.STANDARD,PlanRProductionProfile.PROGRESSIVE_NATIVE),
        pipeline,{it.title},{pipeline=it})
    SwitchRow("Compare completed response bodies (diagnostic)",bodyIdentity){bodyIdentity=it}
    SettingsHint("Hashes completed authorized response bodies; adds CPU cost. Run matched on/off controls. The historic retry below uses its own default-off setting.")
    if(!confirm || reference!=candidate){
        val config=PlanVTransportConfig(reference,if(confirm)candidate else null,pipeline,bodyIdentity=bodyIdentity)
        SettingRow(config.label,onClick={
            PlanRProductionBenchmark.startTransport(app,config)
        })
    }
    SettingRow("Retry five historic transport cells",onClick={PlanRProductionBenchmark.startAllTransports(app)})
    SettingsHint("The historic retry repeats five previously unsuccessful cells across both pipelines; it is not a production comparison or confirmation.")
    SettingsHint("Uses the selected 1, 4 or 8 local replay feeds. Screening covers eight balanced blocks. Confirmation covers ten paired blocks. Each attempt restarts twice at the same replay position and plays for 60 seconds. Each run pauses after 20 minutes or approximately 512 MiB. Select Compare again with the same setup to continue.")
}

@Composable
private fun SettingsHint(message: String) {
    Text(message, style = UiType.footnote,
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 14.dp))
}

@Composable
private fun SettingsSubheading(label: String) {
    Text(label, style = UiType.subhead.copy(fontWeight = FontWeight.SemiBold, color = UiInk.primary),
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp))
}

/** A real compact menu, not a second permanently visible list. Material's
 * focusable popup handles Back/outside dismissal; one pressable anchor on TV. */
@Composable
private fun <T> SettingsDropdown(
    label: String, options: List<T>, current: T, optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Box(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)
                .pressable(scaleTo = 0.99f) { expanded = !expanded }
                .semantics { role = Role.Button; stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .clip(RoundedCornerShape(12.dp)).background(UiInk.surfaceHigh)
                .heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(label, style = UiType.footnote)
                    Text(optionLabel(current), style = UiType.body)
                }
                Icon(Icons.Rounded.ExpandMore, null, tint = UiInk.secondary)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    val chosen = option == current
                    DropdownMenuItem(
                        text = { Text(optionLabel(option), style = UiType.body) },
                        onClick = { expanded = false; onSelect(option) },
                        modifier = Modifier.then(if (chosen) Modifier.focusRequester(selectedFocus) else Modifier)
                            .tvFocusRing().semantics { role = Role.RadioButton; selected = chosen },
                        trailingIcon = if (chosen) {
                            { Icon(Icons.Rounded.Check, "Selected", tint = UiInk.accent) }
                        } else null,
                    )
                }
                LaunchedEffect(Unit) {
                    if (options.contains(current)) runCatching { selectedFocus.requestFocus() }
                }
            }
        }
    }
}

private fun streamPlatformLabel(platform: String): String {
    val name = platform.lowercase().split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
        .replace("Dash", "DASH").replace("Hls", "HLS")
    return if (platform == "WEB_DASH") "$name (default)" else name
}

@Composable
internal fun PlanJRenderingSettings(app:AppState,closeViewerOnApply:Boolean=false){
    val s=app.settings
    val registry=PlanJProfileRegistry
    if(!app.isTv&&!s.mobileRendererExperiments){
        SettingRow("Mobile renderer","GLES + HWUI")
        SettingsHint("Production configuration. Track map uses GLES and timing tower uses HWUI.")
        return
    }
    var draft by remember(s.planJSelection,s.planJCustom){mutableStateOf(s.planJSelection.copy(custom=s.planJCustom))}
    val entry=draft.entry
    fun select(e:PlanJProfileRegistry.Entry){draft=draft.copy(id=e.id)}
    fun menuValue(entries:List<PlanJProfileRegistry.Entry>)=entries.firstOrNull{it.canonical==entry.canonical}?:entry
    SettingsDropdown("Mobile Rendering",registry.mobile,menuValue(registry.mobile),{it.label},::select)
    SettingsDropdown(if(app.isTv)"Android TV Rendering" else "TV test profiles (this phone only)",registry.tv,menuValue(registry.tv),{it.label},::select)
    SettingsHint(planJProfileDescription(entry))
    if(entry.kind==PlanJProfileRegistry.Kind.CUSTOM){
        val c=draft.custom
        fun change(v:PlanJProfileRegistry.Vector){draft=draft.copy(custom=v)}
        SettingsDropdown("Map backend",PlanJProfileRegistry.MapBackend.entries.toList(),c.map,{it.name}){change(c.copy(map=it))}
        SettingsDropdown("Tower backend",PlanJProfileRegistry.TowerBackend.entries.toList(),c.tower,{it.name}){
            change(c.copy(tower=it,panel=if(it==PlanJProfileRegistry.TowerBackend.HWUI)PlanJProfileRegistry.PanelStrategy.TOWER_ONLY else PlanJProfileRegistry.PanelStrategy.INLINE))
        }
        SettingsDropdown("Panel isolation",PlanJProfileRegistry.PanelStrategy.entries.toList(),c.panel,{it.name}){change(c.copy(panel=it))}
        SwitchRow("Texture atlas",c.atlas){change(c.copy(atlas=it,instancing=c.instancing&&it))}
        SwitchRow("GLES instancing",c.instancing){change(c.copy(instancing=it,atlas=c.atlas||it))}
        SwitchRow("Coordinated HUD clock and scheduling",c.coordinated){change(c.copy(coordinated=it))}
        SwitchRow("Fine tower sprite regions",c.fineTower){change(c.copy(fineTower=it))}
        SwitchRow("Retain circuit display list",c.retainCircuit){change(c.copy(retainCircuit=it))}
        SwitchRow("Retain map event display list",c.retainMapEvents){change(c.copy(retainMapEvents=it))}
        SwitchRow("Plain native map",c.plainMap){change(c.copy(plainMap=it))}
        SwitchRow("Plain native tower",c.plainTower){change(c.copy(plainTower=it))}
        SwitchRow("Full tower redraw",c.fullTowerRedraw){change(c.copy(fullTowerRedraw=it))}
        SwitchRow("Tower row offscreen layer",c.rowOffscreen){change(c.copy(rowOffscreen=it))}
        SwitchRow("EGL damage",c.damage){change(c.copy(damage=it))}
        SwitchRow("Coalesce map motion under load",c.motionAdmission){change(c.copy(motionAdmission=it))}
        SwitchRow("Swappy",c.swappy){change(c.copy(swappy=it))}
        SwitchRow("ADPF",c.adpf){change(c.copy(adpf=it))}
        SwitchRow("Raw marker surfaces (requires admission)",c.raw){change(c.copy(raw=it,fullRawMap=c.fullRawMap&&it,fullRawTower=c.fullRawTower&&it,combinedRaw=c.combinedRaw&&it))}
        if(c.raw){
            SwitchRow("Complete raw map",c.fullRawMap){change(c.copy(fullRawMap=it,combinedRaw=c.combinedRaw&&it))}
            SwitchRow("Complete raw tower",c.fullRawTower){change(c.copy(fullRawTower=it,combinedRaw=c.combinedRaw&&it))}
            SwitchRow("Combined raw surface",c.combinedRaw){change(c.copy(combinedRaw=it,fullRawMap=c.fullRawMap||it,fullRawTower=c.fullRawTower||it))}
        }
        SettingsHint("Independent HWUI and raw GLES surfaces use the same production map/tower, and can be mixed on separate panels. Driver selection remains enabled. Unsupported geometry or device capability uses the inline painter and reports fallback. Combined uses a single bounded surface where the complete panel region fits.")
    }
    val errors=draft.errors()
    if(errors.isNotEmpty())SettingsHint("Cannot apply: "+errors.joinToString())
    if(app.isTv)SettingsHint("TV configuration is independent of mobile. Verify actual renderer activation in Diagnostics; unsupported routes report fallback.")
    // A long backend/status string must never consume the label's horizontal space.
    SettingsSubheading("Saved request")
    SettingsHint(s.planJSelection.entry.label)
    SettingsSubheading("Last recorded activation")
    SettingsHint(s.planJRuntimeStatus)
    SettingsHint("Apply switches the local HUD without restarting playback. HWUI and raw GLES profiles use the normal window compositor, preserving floating, overlapping and translucent layouts. Combined profiles share a timing clock and retain separate layers for correct stacking. Full raster paths retain a bounded memory budget.")
    if(errors.isEmpty())SettingRow("Apply renderer configuration",onClick={
        if(s.applyPlanJSelection(draft)&&closeViewerOnApply){app.layoutSheetOpen=false;app.chromeVisible=false}
    })

    SettingRow("Cancel changes",onClick={draft=s.planJSelection.copy(custom=s.planJCustom)})
    SettingRow("Reopen local HUD",onClick={s.reopenPlanJHud()})
    SettingRow("Restore Original",onClick={s.applyPlanJSelection(s.planJSelection.copy(id="J-MOB-00"))})
    SettingRow("Restore Last Working Configuration",onClick={s.applyPlanJSelection(s.planJLastWorking)})
}

@Composable
fun SettingsScreen(app: AppState) {
    val s = app.settings
    val list = rememberLazyListState()
    val density = LocalDensity.current
    var openSection by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggle(section: String) { openSection = if (openSection == section) null else section }
    fun back() { if (openSection != null) openSection = null else app.back() }
    BackHandler(enabled = openSection != null) { openSection = null }
    val scrolled by remember {
        derivedStateOf { if (list.firstVisibleItemIndex > 0) Float.MAX_VALUE else list.firstVisibleItemScrollOffset.toFloat() }
    }
    val span = with(density) { 50.dp.toPx() }
    val page = remember { androidx.compose.ui.focus.FocusRequester() }
    Box(Modifier.fillMaxSize().background(UiInk.background)) {
        LazyColumn(Modifier.fillMaxSize().underTopBar(page), state = list,
            horizontalAlignment = Alignment.CenterHorizontally) {
            item(key = "header") {
                Spacer(Modifier.statusBarsPadding().height(BrowseLayoutPolicy.topBarHeightDp(density.fontScale).dp))
                Text("Settings", style = UiType.largeTitle,
                    modifier = Modifier.widthIn(max = 860.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp))
            }
            item(key = "account") {
                SettingsSection("Account", "Manage your F1 TV subscription and sign-in", Icons.Rounded.AccountCircle,
                    openSection == "account", { toggle("account") }) {
                    SettingRow("F1 TV", app.tier.lowercase().replaceFirstChar { it.uppercase() })
                    SettingsHint("The subscription currently linked to this app.")
                    SettingRow("Manage F1 TV account", onClick = app::openAccountPage) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, "Opens in your browser", tint = UiInk.secondary, modifier = Modifier.size(18.dp))
                    }
                    SettingsHint("Open F1's website to manage your account and subscription.")
                    SettingRow("Sign out", onClick = app::signOut)
                    SettingsHint("Disconnect this device from your F1 TV account.")
                }
            }
            item(key = "appearance") {
                SettingsSection("Appearance", "${s.style.label} · ${s.style.resolve(s.appearance).label}", Icons.Rounded.Palette,
                    openSection == "appearance", { toggle("appearance") }) {
                    SettingsHint("Theme")
                    StyleChoices(s)
                    val fixed = s.style.fixedMode
                    if (fixed == null) {
                        SettingsHint("Color mode")
                        AppAppearance.entries.forEach { appearance ->
                            ChoiceRow(appearance.label, s.appearance == appearance) { s.updateAppearance(appearance) }
                        }
                    } else {
                        SettingsHint("${s.style.label} uses ${fixed.label} mode. Your color preference is saved.")
                    }
                }
            }
            item(key = "decoder") {
                SettingsSection("Video decoder", "Choose how multiple feeds are decoded", Icons.Rounded.Memory,
                    openSection == "decoder", { toggle("decoder") }) {
                    ChoiceRow("Single decoder", s.decoderMode == DecoderMode.SINGLE) { app.setDecoderPreference(DecoderMode.SINGLE) }
                    SettingsHint("Combines compatible feeds into one video stream for one hardware decoder. Can reduce decoder overhead, especially on TVs. Requires compatible feeds from the same session; memory still depends on video size.")
                    ChoiceRow("Multiple decoders", s.decoderMode == DecoderMode.MULTIPLE) { app.setDecoderPreference(DecoderMode.MULTIPLE) }
                    SettingsHint("Plays feeds independently using separate video decoders. Supports more source combinations but can use more memory, power and decoder capacity.")
                    SettingsHint("Your choice is remembered. If single-decoder startup fails, retry or choose multiple decoders.")
                    if (s.decoderMode == DecoderMode.SINGLE && app.decoderMode == DecoderMode.MULTIPLE && app.tiles.isNotEmpty()) {
                        SettingsHint("The current stream is using normal playback. Your saved choice will be tried again for the next compatible selection.")
                    }
                }
            }
            item(key = "playback") {
                SettingsSection("Playback", "Commentary and language", Icons.Rounded.PlayCircleOutline,
                    openSection == "playback", { toggle("playback") }) {
                    SettingsDropdown("Commentary", Settings.COMMENTARY.map { it.first }, s.commentary,
                        { code -> Settings.COMMENTARY.firstOrNull { it.first == code }?.second ?: code },
                        s::updateCommentary)
                    SettingsHint("Preferred commentary language. Available audio depends on the selected F1 broadcast.")
                    SettingsHint("Closed captions and caption appearance are managed directly in the player.")
                }
            }
            item(key = "onboards") {
                SettingsSection("Onboard", "Choose the information shown on driver feeds", Icons.Rounded.Speed,
                    openSection == "onboards", { toggle("onboards") }) {
                    SettingsSubheading("Speed unit")
                    SettingsDropdown("Display speed in", listOf(Settings.MPH, Settings.KMH), s.speedUnit,
                        { if (it == Settings.KMH) "km/h" else "mph" }, s::updateSpeedUnit)
                    SettingsHint("Controls the units used for the driver's speed.")
                    SettingsSubheading("Visible metrics")
                    SettingsHint("Choose which fields appear in the onboard information badge. The driver name and number remain visible; timing data depends on F1's coverage.")
                    OnboardMetric.entries.forEach { metric ->
                        SwitchRow(metric.label, metric in s.onboardMetrics) { s.updateOnboardMetric(metric, it) }
                        SettingsHint(metric.description)
                    }
                    SettingsHint("Badge size, position and opacity can be adjusted in the player's timing overlay controls.")
                }
            }
            item(key = "live") {
                SettingsSection("Live races", "Race reminders", Icons.Rounded.Flag,
                    openSection == "live", { toggle("live") }) {
                    SwitchRow("Driver of the Day reminder", s.votePrompt, s::updateVotePrompt)
                    SettingsHint("With six laps remaining in a live Grand Prix, offers to open F1's Driver of the Day vote. Does not submit a vote automatically.")
                }
            }
            item(key = "map") {
                SettingsSection("Track map", "Driver selection and timing alignment", Icons.Rounded.Map,
                    openSection == "map", { toggle("map") }) {
                    SwitchRow("Select driver dots", s.mapDriverSelection, s::updateMapDriverSelection)
                    SettingsHint("Allows selecting a car on the map to switch an onboard or inspect its pit-stop position.")
                    SettingRow("Timing offset", "%+.1f s".format(app.mapOffsetMs / 1000f))
                    SettingsHint("Aligns the timing data with the video. A negative offset shows earlier timing data; adjust if the cars are ahead of the picture.")
                    SettingRow("Earlier by 1 second", onClick = { app.nudgeMapOffset(-1_000L) })
                    SettingRow("Later by 1 second", onClick = { app.nudgeMapOffset(1_000L) })
                    SettingRow("Reset to −7 s", onClick = { app.nudgeMapOffset(-7_000L - app.mapOffsetMs) })
                    SettingsHint("Restore the usual timing correction. Map style, placement, opacity and labels remain adjustable per layout from the player.")
                }
            }
            item(key = "advanced") {
                SettingsSection("Advanced", "Playback, streaming, DRM and rendering", Icons.Rounded.Tune,
                    openSection == "advanced", { toggle("advanced") }) {
                    SettingsSubheading("Playback")
                    SwitchRow("Temperature-based playback adjustments", s.thermalPlaybackAdaptation, app::setThermalPlaybackAdaptation)
                    SettingsHint("Automatically adjusts supported playback behavior when your device heats up. Turning this off does not disable Android's thermal protection.")
                    SwitchRow("Stream stats on tiles", s.showStats, s::updateShowStats)
                    SettingsHint("Show the current stream resolution, bitrate and playback statistics on video tiles.")
                    SettingsSubheading("Camera preparation")
                    SettingsDropdown("Maximum preparation", CameraLevel.entries.toList(), s.cameraLevel,
                        { it.title }) { s.updateCameraLevel(it); app.resetCameraWork() }
                    SettingsHint("Playback takes priority. A TV with limited memory can prepare camera information without playing hidden video.")
                    SwitchRow("Rolling onboard cache (A13)", s.a13CacheEnabled) {
                        s.updateA13Cache(it); app.resetCameraWork()
                    }
                    SettingsHint("Keeps short video segments near the replay position for faster camera changes on supported devices. Uses extra data and memory. You can run the A13 test with this off.")
                    SwitchRow("Anticipate Smart Director cameras", s.predictCameras) {
                        s.updateCameraPrediction(it); app.resetCameraWork()
                    }
                    SwitchRow("Small camera previews", s.previewCameras) {
                        s.updateCameraPreviews(it); app.resetCameraWork()
                    }
                    SettingsHint("Onboards request 540p by default. Available quality depends on the feed and playback device. Individual camera quality settings stay fixed.")
                    SettingsSubheading("Streaming and DRM")
                    SwitchRow("Software DRM", s.softwareDrm, s::updateSoftwareDrm)
                    SettingsHint("Requests authorized Widevine L3 playback. Some devices are more stable in this mode. When off, normal hardware-secure negotiation is used. Content availability and capture restrictions still apply.")
                    SettingRow("Processing engine","Rust")
                    SettingsHint("Rust is always requested for supported stitching, commentary and timing processing. Android decoding and DRM are unchanged; unsupported paths retain automatic compatibility fallback.")
                    SettingsDropdown("Streaming type", F1TvApi.PLATFORMS.toList(), s.platform, ::streamPlatformLabel, app::choosePlatform)
                    SettingsHint("Selects the F1 TV player profile requested for streams. The actual manifest and available qualities depend on the session and account. Web DASH is the default.")
                    SettingsSubheading("Rendering")
                    PlanJRenderingSettings(app)
                    if(app.isTv||s.mobileRendererExperiments){
                        SwitchRow("Retain compatible clear renderer",s.clearSceneOwnerReuseExperiment,s::updateClearSceneOwnerReuseExperiment)
                        SwitchRow("Prepare clear composed timeline before handoff (experimental)",
                            s.archiveTimelinePreflightExperiment,s::updateArchiveTimelinePreflightExperiment)
                        SwitchRow("Clear-video SurfaceView", s.clearSceneSurfaceExperiment, s::updateClearSceneSurfaceExperiment)
                        SettingsHint("Experimental independent video surface for compatible clear replays. Turning it off uses the existing TextureView path. Some devices capture independent surfaces differently. Protected video and Cast capture rules are unchanged. Applies to the next playback.")
                        SwitchRow("Independent texture latch", s.independentTextureLatch, s::updateIndependentTextureLatch)
                        SettingsHint("Separates decoder texture acquisition from rendering using a shared graphics context. Turning it off uses the original single-context renderer. Change only when troubleshooting; applies to the next playback.")
                    }
                    SettingsHint(if (app.isTv) "On a TV, start with a compatible single-decoder layout and supported secondary feed quality."
                        else "At faster playback speeds, smoothness depends on the display refresh rate, temperature and rendering capacity.")
                }
            }
            item(key = "diagnostics") {
                SettingsSection("Diagnostics", "Recording and troubleshooting information", Icons.Rounded.Code,
                    openSection == "diagnostics", { toggle("diagnostics") }) {
                    if(!app.isTv){
                        SwitchRow("Developer rendering experiments",s.mobileRendererExperiments){enabled->
                            if(!PlanJBenchmarkRequest.running&&!PlanRBenchmarkRequest.running){
                                s.updateMobileRendererExperiments(enabled)
                            }
                        }
                        SettingsHint("Temporary renderer comparison controls for this phone only. Off on app restart. Turning off restores GLES + HWUI; TV settings are independent.")
                    }
                    if(app.isTv||s.mobileRendererExperiments){
                        SettingsDropdown("Original overlay renderer (comparison)", OverlayRendererMode.entries.toList(),
                            s.overlayRendererMode, { it.label }, s::updateOverlayRendererMode)
                        SettingsHint("Experimental track, edge and pit map foregrounds and visible timing tower rows. Compose is the control; native and OpenGL reuse overlay graphics. No video or DRM change. Compare the same race and layout with diagnostics enabled.")
                        SwitchRow("Experimental OpenGL performance hints", s.overlayPerformanceHints, s::updateOverlayPerformanceHints)
                        SettingsHint("Android 12+ performance hints for the dedicated overlay rendering thread only, if supported by the device. Off by default. Reopen the map after changing this setting. Compare with hints off before enabling permanently.")
                    }
                    BenchmarkResultsButton()
                    SwitchRow("Enable diagnostic logs", s.diagnosticLogging) { enabled ->
                        if(!enabled){
                            if (app.rustSelectionShadowEnabled) app.updateRustSelectionShadow(false)
                            app.updateRustMapPose(false)
                            app.updateRustArchiveSchedulerShadow(false)
                        }
                        s.updateDiagnosticLogging(enabled)
                    }
                    SettingsHint("Records app and playback diagnostics locally in Download/Pitwall. Files rotate at 5 MB. When off, technical details are hidden from the Layout sheet. Full system traces require Android system tracing or ADB.")
                    if (app.isTv || s.mobileRendererExperiments || s.diagnosticLogging ||
                        app.manualSelectionCandidate || app.rustArchiveCacheCandidateEnabled || app.rustArchiveLaneCandidateEnabled) {
                        SwitchRow("Rust replay session authority (experimental)",app.rustSelectionCandidateEnabled) { enabled ->
                            if (!PlanRBenchmarkRequest.running) app.updateRustSelectionCandidate(enabled)
                        }
                        SettingsHint("For an installed clear multifeed replay, Rust decides eligible camera, seek and playback controls. The app applies Android effects. This option works with diagnostic logs off and resets when the replay session closes.")
                        SwitchRow("Rust validated metadata lookup (A2 experimental)",app.rustArchiveCacheCandidateEnabled) { enabled ->
                            if (!PlanRBenchmarkRequest.running) app.updateRustArchiveCacheCandidate(enabled)
                        }
                        SettingsHint("Uses the Rust index and payload leases for eligible clear replay metadata. The app verifies the offer, freshness and authorization. Resets on app restart.")
                        SwitchRow("Rust archive group lanes (A2 experimental)",app.rustArchiveLaneCandidateEnabled) { enabled ->
                            if (!PlanRBenchmarkRequest.running) app.updateRustArchiveLaneCandidate(enabled)
                        }
                        SettingsHint("Rust decides eligible archive queue admissions and worker limits. The app enforces provider and device limits. Resets on app restart.")
                    }
                    if (s.diagnosticLogging) {
                        SwitchRow("Descriptor-only clear sources (experimental)",s.descriptorOnlyClearTrial,s::updateDescriptorOnlyClearTrial)
                        SettingsHint("Experimental retained clear-atlas preparation. Fallback qualification is incomplete; resets when the app restarts.")
                        SwitchRow("Rust selection shadow (A2)",app.rustSelectionShadowEnabled,app::updateRustSelectionShadow)
                        SettingsHint("Compares selection, latest seek and playback-control decisions with Rust while Kotlin remains authoritative. Diagnostic logs only; no change to decoder, transport or playback mode.")
                        SwitchRow("Rust archive scheduler shadow (A2)",app.rustArchiveSchedulerShadowEnabled,app::updateRustArchiveSchedulerShadow)
                        SettingsHint("Observes group admission and retirement in the next archive composition using a Rust scheduling model. Kotlin remains authoritative. No network or playback changes; resets on restart.")
                        SwitchRow("Rust Track map pose (A2 experimental)",app.rustMapPoseEnabled,app::updateRustMapPose)
                        SettingsHint("Local Track map only: batched native projection and dot damping; labels and rendering remain existing. Detailed HUD quality tracing uses the Kotlin control. Resets on restart; not yet performance-qualified.")
                        SettingsSubheading("Plan R real playback benchmarks")
                        SettingsDropdown("Playback diagnostic profile", PlanRProductionProfile.entries.toList(), PlanRBenchmarkRequest.profile, { it.title }, { PlanRProductionBenchmark.selectManual(app,it) })
                        SettingsHint(PlanRBenchmarkRequest.profile.description)
                        SettingsHint(PlanRProductionBenchmark.status)
                        if(PlanRBenchmarkRequest.running) SettingRow("Stop Plan R benchmark",onClick={PlanRProductionBenchmark.stop()})
                        else {
                            PlanVTransportControls(app)
                            SettingRow("Compare ordinary picker preparation",onClick={PlanRProductionBenchmark.startPickerComparison(app)})
                            PlanVOverlayControls(app)
                            SettingRow("Run automatic Plan R comparison",onClick={PlanRProductionBenchmark.start(app)})
                            SettingRow("Run automatic progressive Rust playback test",onClick={PlanRProductionBenchmark.startProgressiveScenarios(app)})
                            SettingsHint("Start with one audible replay feed. Tests stationary cold composition, 1/4/8 feeds, forward/back seeks, feed removal and a controlled app-only media interruption. Run once on Wi-Fi and once on mobile data; Android network settings are not changed.")
                            SettingRow("Run matched 1/4/8 device windows",onClick={PlanRProductionBenchmark.startDeviceWindows(app)})
                            SettingsHint("Three 60-second windows at the current overlay, quality, renderer and refresh setting. Run separately at 60 Hz and 120 Hz, or TextureView and clear SurfaceView; controls remain yours. Reports actual attached output, sampled refresh, thermal and rendition evidence, not physical scanout.")
                            SettingRow("Run real 1/4/8-feed transition matrix",onClick={PlanRProductionBenchmark.startScenarios(app)})
                            SettingsHint("Start with one feed in an ordinary replay layout. Tests four overlay combinations for 60 seconds each. Stopping retains the current selection.")
                            SettingRow("Observe current live / replay / Cast session",onClick={PlanRProductionBenchmark.startObservation(app)})
                            if(ShizukuDiagnostics.ready)SettingRow("Observe with system FrameTimeline trace",onClick={PlanRProductionBenchmark.startObservation(app,true)})
                            SettingsHint("Observation does not change playback. Use normal controls to test transitions. Receiver acknowledgements and codec output are not physical scanout.")
                        }
                        SettingsHint("Uses selected replay and feeds on this device. Protocol fallback is not a successful protocol test. Profiles reset when diagnostic logging is disabled or the app restarts.")
                        val planRContext=androidx.compose.ui.platform.LocalContext.current
                        LaunchedEffect(PlanRBenchmarkRequest.profile, PlanRBenchmarkRequest.running) {
                            if (!PlanRBenchmarkRequest.running && PlanRBenchmarkRequest.profile != PlanRProductionProfile.STANDARD) {
                                PlanRBenchmarkRequest.prepare?.invoke(planRContext)
                            }
                        }
                        SettingRow("Log status", DiagnosticLogs.status)
                        if(!app.isTv){
                            val diagnosticContext=androidx.compose.ui.platform.LocalContext.current
                            SettingsSubheading("Enhanced system diagnostics (Shizuku)")
                            SettingsHint(ShizukuDiagnostics.status)
                            SettingRow("Enable enhanced diagnostics",onClick={ShizukuDiagnostics.enable(diagnosticContext)})
                            SettingRow("Disable enhanced diagnostics",onClick={ShizukuDiagnostics.disable()})
                            SettingsHint("Permission is optional. Read-only snapshots are collected automatically outside timed measurements. System traces are a separate action in Layout > Diagnostics.")
                            SettingsSubheading("Startup / seek capture")
                            SettingsHint(DiagnosticLogs.planJWindowStatus)
                            SettingRow("Start startup / seek check",onClick={DiagnosticLogs.requestPlanJLifecycleWindow(s.planJSelection)})
                            SettingRow("Cancel physical capture",onClick={DiagnosticLogs.requestPlanJWindow(0)})
                            SettingsHint("Start before opening a replay, or before a seek. These measurements are separate from steady battery windows.")
                        }
                    }
                }
            }
            item(key = "updates") {
                SettingsSection("Updates", "Check for a new version", Icons.Rounded.Refresh,
                    openSection == "updates", { toggle("updates") }) {
                    SettingRow("Check for updates", onClick = app.updater::checkNow)
                    SettingsHint("GrandVisor also checks for updates when it opens.")
                }
            }
            item(key = "help") {
                val context = androidx.compose.ui.platform.LocalContext.current
                SettingsSection("Help", "Report a problem", Icons.Rounded.HelpOutline,
                    openSection == "help", { toggle("help") }) {
                    SettingRow("Report a problem", onClick = { CrashReports.reportProblem(context) })
                    SettingsHint("Opening the form sends your app version, device make and model, and Android version to GitHub. You can edit the report before posting it publicly.")
                }
            }
            item(key = "version") {
                Column(Modifier.widthIn(max = 860.dp).fillMaxWidth()
                    .padding(start = 36.dp, end = 36.dp, top = 24.dp, bottom = 40.dp)) {
                    GrandVisorWordmark(height = 22.dp, maxWidth = 160.dp)
                    Text("${BuildConfig.VERSION_NAME} · built ${BuildConfig.BUILT_AT}",
                        style = UiType.caption, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        TopBar(
            title = "Settings",
            fill = { (scrolled / span).coerceIn(0f, 1f) },
            titleIn = { ((scrolled - span * 0.6f) / (span * 0.4f)).coerceIn(0f, 1f) },
            leading = { backdrop -> GlyphButton(Icons.Rounded.ArrowBackIosNew, "Back", backdrop = backdrop) { back() } },
            below = page,
        )
    }
}

/**
 * Shown when the account signed in has no F1 TV plan with video, so nothing would play. Says
 * why, and how US viewers with Apple TV get Premium onto their F1 TV account: by linking their
 * Apple account to it on F1 TV. Offers F1 TV's site, or signing in with another account.
 */
@Composable
fun PlanPrompt(app: AppState) {
    if (!app.planPromptOpen) return
    androidx.compose.ui.window.Dialog(onDismissRequest = { app.closePlanPrompt(false) }) {
        Column(
            Modifier
                .widthIn(max = 460.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
                .background(UiInk.surface)
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
        ) {
            val context = androidx.compose.ui.platform.LocalContext.current
            var browserMissing by remember { mutableStateOf(false) }
            Text("This account can't play video yet", style = UiType.title2)
            Text(
                "You're signed in, but this F1 TV account doesn't have a plan that includes video, so F1 won't stream anything to it.",
                style = UiType.subhead,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                "Get F1 TV Premium with Apple TV in the US? Link your Apple account to this F1 TV account on F1 TV's website or app (look for Activate). Once your F1 account shows Premium, reopen GrandVisor.",
                style = UiType.subhead,
                modifier = Modifier.padding(top = 10.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                SecondaryButton("Open F1 TV") {
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://f1tv.formula1.com"))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    browserMissing = try {
                        context.startActivity(intent)
                        false
                    } catch (_: android.content.ActivityNotFoundException) {
                        true
                    } catch (_: SecurityException) {
                        true
                    }
                }
                PrimaryButton("OK") { app.closePlanPrompt(false) }
            }
            if (browserMissing) Text(
                "This device can’t open a browser. Visit f1tv.formula1.com on another device.",
                style = UiType.footnote,
                modifier = Modifier.padding(top = 8.dp).semantics {
                    liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
                },
            )
            Text(
                "Use another account",
                style = UiType.subhead,
                modifier = Modifier.align(Alignment.End).pressable { app.closePlanPrompt(true) }.padding(top = 14.dp),
            )
        }
    }
}
