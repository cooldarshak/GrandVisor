package app.grandvisor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.PickerPreviewView
import app.grandvisor.scene.SceneCodecTimestampCorrelation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal data class PickerOnboards(val owner: SceneCodecTimestampCorrelation, val atlas: InstalledAtlasDescriptor,
                                   val cameras: List<Pair<Channel, Int>>)

/** Keep the original accessible grid and D-pad order. Only settled rows
 * generate interest. No composition reads the clock or a per-frame bitmap. */
@Composable
internal fun PickerOnboards(app: AppState, sheet: FeedPicker, list: LazyListState, rows: List<List<Channel>>) {
    var visible by remember(sheet) { mutableStateOf<List<Channel>>(emptyList()) }
    var ready by remember(sheet) { mutableStateOf<PickerOnboards?>(null) }
    LaunchedEffect(sheet, rows, list) {
        snapshotFlow {
            val layout = list.layoutInfo
            if (list.isScrollInProgress) emptyList() else layout.visibleItemsInfo.flatMap { row ->
                val key = row.key as? String
                val i = key?.removePrefix("feed-row-")?.toIntOrNull()
                if (i == null || row.offset + row.size / 2 !in layout.viewportStartOffset..layout.viewportEndOffset)
                    emptyList() else rows.getOrNull(i).orEmpty()
            }.filter { it.racingNumber != null }
        }.collectLatest {
            if (it.isEmpty()) {
                visible = emptyList()
                ready = null
                app.pickerViewport(sheet, emptyList())
                return@collectLatest
            }
            delay(if (app.isTv) 300L else 140L)
            visible = it
            app.pickerViewport(sheet, it)
        }
    }
    LaunchedEffect(sheet) {
        while (app.picker === sheet) {
            ready = app.pickerOnboards(sheet, visible)
            delay(200L)
        }
    }
    val strip = ready ?: return
    key(strip) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
            val height = minOf(64.dp, maxWidth / strip.cameras.size * (9f / 16f))
            val width = height * (16f / 9f) * strip.cameras.size
            Box(Modifier.width(width).height(height).align(Alignment.Center).background(Color.Black)) {
                AndroidView(factory = { context ->
                    PickerPreviewView(context, strip.owner, strip.atlas, strip.cameras.map { it.second })
                }, onRelease = { it.detachOutput() }, modifier = Modifier.fillMaxSize())
                Row(Modifier.fillMaxSize()) {
                    for ((channel, _) in strip.cameras) {
                        val label = channel.tla?.takeIf(String::isNotBlank) ?: channel.racingNumber.toString()
                        val picked = channel in sheet.selected
                        val frame = if (picked) UiInk.selection else UiInk.outline
                        val pick = Modifier.semantics {
                            contentDescription = "Onboard preview, " + (channel.driverName ?: label)
                            selected = picked
                        }.pressable(scaleTo = 1f, selection = true) { app.togglePick(channel) }
                        Box(Modifier.weight(1f).fillMaxHeight().border(1.dp, frame)
                            .then(if (app.isTv) Modifier else pick)) {
                            Text(label, style = UiType.footnote, color = Color.White, maxLines = 1,
                                modifier = Modifier.align(Alignment.BottomStart)
                                    .background(Color.Black.copy(alpha = 0.78f)).padding(horizontal = 4.dp))
                        }
                    }
                }
            }
        }
    }
}
