package app.grandvisor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import app.grandvisor.scene.LocalBakedViewerRevisions
import app.grandvisor.scene.BakedVisualOwner
import app.grandvisor.scene.BakedTrackedText
import app.grandvisor.scene.rememberBakedVisualOwner
import app.grandvisor.scene.bakedVisualOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val SECTOR_YELLOW = Color(0xFFFFD60A)
private val SECTOR_GREEN = Color(0xFF30D158)
private val SECTOR_PURPLE = Color(0xFFBF5AF2)
private val SECTOR_EMPTY = Color.White.copy(alpha = 0.18f)

/** How long a finished lap's time stays up before the running clock takes over again. */
private const val LAP_SHOWN_MS = 6_000L

private fun Pace.color(lap: Boolean = false) = when (this) {
    Pace.PURPLE -> SECTOR_PURPLE
    Pace.GREEN -> SECTOR_GREEN
    // A lap that's neither a best nor a personal best is shown plain, as on the broadcast.
    Pace.YELLOW -> if (lap) Color.White else SECTOR_YELLOW
    Pace.NONE -> SECTOR_EMPTY
}

private val digits = TextStyle(
    color = Color.White,
    fontSize = 13.sp,
    fontWeight = FontWeight.SemiBold,
    fontFamily = FontFamily.Default,
    fontFeatureSettings = "tnum",
)

/** The car's speed for an onboard's corner, following the picture the way the card does. */
@Composable
fun SpeedReadout(app: AppState, timing: SessionTiming, number: String, modifier: Modifier = Modifier) {
    LaunchedEffect(timing) { app.loadSpeeds(timing) }
    val kmh = timing.speeds[number]?.kmhAt(rememberMapTime(app)) ?: return
    val unit = app.settings.speedUnit
    val scale = app.speedReadoutScale
    Row(
        modifier
            .clip(RoundedCornerShape(6.dp * scale))
            .background(Color.Black.copy(alpha = 0.72f))
            .padding(horizontal = 8.dp * scale, vertical = 5.dp * scale),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text("${speedIn(kmh, unit)}", style = digits.copy(fontSize = (17f * scale).sp, fontWeight = FontWeight.Bold))
        Spacer(Modifier.width(4.dp * scale))
        Text(
            if (unit == Settings.KMH) "km/h" else "mph",
            style = digits.copy(fontSize = (11f * scale).sp, color = Color.White.copy(alpha = 0.75f)),
            modifier = Modifier.padding(bottom = 1.dp * scale),
        )
    }
}

private fun running(ms: Long): String {
    val tenths = ms / 100
    // Hot badge path. Avoid creating a Formatter for each driver at 10 Hz.
    val seconds = tenths / 10 % 60
    return buildString(8) {
        append(tenths / 600)
        append(':')
        if (seconds < 10) append('0')
        append(seconds)
        append('.')
        append(tenths % 10)
    }
}

/**
 * The broadcast's driver card for an onboard: position, number and name in the team colour, the
 * three sector bars as they're set (yellow, green for a personal best, purple for the best of
 * all), the clock running through the lap, the lap time when it's done, and the gap. Follows
 * the picture the same way the map does. The caller sets its width.
 */
@Composable
fun DriverCard(app: AppState, timing: SessionTiming, number: String, name: String?, modifier: Modifier = Modifier, compact: Boolean = false) {
    val laps = timing.laps[number] ?: return
    val now = rememberMapTime(app)
    val state = laps.at(now) ?: return
    val driver = timing.drivers[number]
    val team = driver?.color?.let { Color(it) } ?: Color.White
    val surname = (name?.substringAfterLast(' ') ?: driver?.tla ?: number).uppercase()

    val lapJustDone = state.lastLap != null && state.runningMs != null && state.runningMs < LAP_SHOWN_MS
    val clock: Pair<String, Color>? = when {
        state.inPit -> "PIT" to Color.White
        lapJustDone -> state.lastLap!!.time to state.lastLap.pace.color(lap = true)
        state.runningMs != null -> running(state.runningMs) to Color.White
        else -> state.lastLap?.let { it.time to it.pace.color(lap = true) }
    }

    Row(
        modifier
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.72f))
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(team))
        if (compact) {
            // Narrow featured/TV picture windows need the same driver's
            // position, number, surname and lap clock without the 250dp
            // broadcast card covering most of the onboard.
            Column(
                Modifier.weight(1f).padding(start = 5.dp, end = 5.dp, top = 3.dp, bottom = 3.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    state.position?.let {
                        Text("$it", style = digits.copy(color = Color.Black,
                            fontSize = 9.sp, fontWeight = FontWeight.Bold),
                            modifier = Modifier.clip(RoundedCornerShape(2.dp))
                                .background(Color.White).padding(horizontal = 3.dp))
                        Spacer(Modifier.width(3.dp))
                    }
                    Text(number, style = digits.copy(color = team,
                        fontSize = 10.sp, fontWeight = FontWeight.Bold))
                    Spacer(Modifier.width(3.dp))
                    Text(surname, style = digits.copy(fontSize = 10.sp,
                        fontWeight = FontWeight.Bold), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
                clock?.let { (value, color) ->
                    Text(value, style = digits.copy(color = color, fontSize = 10.sp),
                        maxLines = 1, overflow = TextOverflow.Clip)
                }
            }
        } else Column(Modifier.padding(start = 8.dp, end = 10.dp, top = 6.dp, bottom = 7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                state.position?.let {
                    Text(
                        "$it",
                        style = digits.copy(color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold),
                        modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(Color.White).padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                }
                Text(number, style = digits.copy(color = team, fontWeight = FontWeight.Bold))
                Spacer(Modifier.width(6.dp))
                Text(
                    surname,
                    style = digits.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                clock?.let { (text, color) -> Text(text, style = digits.copy(color = color)) }
            }
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    // Just over the line, the bars show the lap that brought the lap time.
                    (if (lapJustDone) state.lapSectors else state.sectors).forEach { cell ->
                        Box(
                            Modifier
                                .size(width = 30.dp, height = 4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(cell?.pace?.color() ?: SECTOR_EMPTY)
                        )
                    }
                }
                Spacer(Modifier.weight(1f).widthIn(min = 8.dp))
                state.gap?.let { Text(it, style = digits.copy(fontSize = 11.sp, color = Color.White.copy(alpha = 0.75f))) }
            }
        }
    }
}



// Store the values the badge can actually draw. Ignore unrelated tower
// fields, hidden metrics and sub-tenth clock movement. The shared clock
// is still sampled on every tick, including a seek or pit transition.
internal data class BadgeSample(val position: Int?, val lapClock: Pair<String, Color>?,
    val gap: String?, val sectors: List<SectorCell?>?, val kmh: Int?)

internal fun badgeSample(state: CardState?, metrics: Set<OnboardMetric>, kmh: Int?): BadgeSample {
    val completed = state?.lastLap != null && state.runningMs != null && state.runningMs < LAP_SHOWN_MS
    val clock = when {
        OnboardMetric.LAP_TIME !in metrics || state == null -> null
        state.inPit -> "PIT" to Color.White
        completed -> state.lastLap!!.time to state.lastLap.pace.color(lap = true)
        state.runningMs != null -> running(state.runningMs) to Color.White
        else -> state.lastLap?.let { it.time to it.pace.color(lap = true) }
    }
    return BadgeSample(state?.position.takeIf { OnboardMetric.POSITION in metrics }, clock,
        state?.gap.takeIf { OnboardMetric.GAP in metrics },
        (if (completed) state?.lapSectors else state?.sectors).takeIf { OnboardMetric.SECTORS in metrics },
        kmh.takeIf { OnboardMetric.SPEED in metrics })
}

/**
 * One compact onboard visual, rather than a separate bottom driver card and top speed pill.
 * The lap-state and colour semantics are exactly those of DriverCard above. The sector strip
 * remains on the second row, but *all* text stays in one horizontal row. Nothing is baked
 * into protected video; this is a normal app UI layer and remains compatible with Cast.
 */
@Composable
fun OnboardInfoBadge(
    app: AppState,
    timing: SessionTiming,
    number: String,
    name: String?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    availableWidthDp: Float = 250f,
    badgeClock: State<Long>? = null,
    bakedRole:String?=null,
) {
    val metrics = app.settings.onboardMetrics
    val showSpeed = OnboardMetric.SPEED in metrics
    val showLap = OnboardMetric.LAP_TIME in metrics
    val showSectors = OnboardMetric.SECTORS in metrics
    if (showSpeed) LaunchedEffect(timing) { app.loadSpeeds(timing) }
    val time = if (metrics.isEmpty()) null else badgeClock ?: rememberMapTimeState(app)
    val needsLapState = showLap || showSectors || OnboardMetric.GAP in metrics || OnboardMetric.POSITION in metrics
    val laps = if (needsLapState) timing.laps[number] else null
    val speeds = if (showSpeed) timing.speeds[number] else null
    val sample = remember(time, metrics, laps, speeds) {
        derivedStateOf(structuralEqualityPolicy()) {
            val now = time?.value ?: 0L
            badgeSample(laps?.at(now, includeRunningTime = showLap || showSectors),metrics,speeds?.kmhAt(now))
        }
    }.value
    val driver = timing.drivers[number]
    val team = driver?.color?.let { Color(it) } ?: Color.White
    val shownName = remember(name, driver?.tla, number, compact) {
        val fullName = (name?.substringAfterLast(' ') ?: driver?.tla ?: number).uppercase()
        if (compact) (driver?.tla ?: fullName.take(3)).uppercase() else fullName
    }
    val speedText = if (showSpeed) {
        val unit = app.settings.speedUnit
        val kmh = sample.kmh
        remember(kmh, unit) {
            if (kmh == null) "--" else "${speedIn(kmh, unit)}${if (unit == Settings.KMH) "km/h" else "mph"}"
        }
    } else null
    // Narrow 334px TV thumbnails cannot display 125% text without overflow. Clamping the
    // effective font within that window preserves the user's setting for larger feeds.
    val widthFactor = (availableWidthDp / 190f).coerceIn(0.55f, 1f)
    val scale = if (compact) minOf(app.speedReadoutScale, 0.78f * widthFactor)
        else app.speedReadoutScale
    OnboardBadgeContent(
        number = number, shownName = shownName,
        position = sample.position, lapClock = sample.lapClock,
        gapText = sample.gap, speedText = speedText, sectorData = sample.sectors,
        team = team, scale = scale, compact = compact, opacity = app.onboardBadgeOpacity,
        modifier = modifier, showSectors = OnboardMetric.SECTORS in metrics,bakedRole=bakedRole,
    )
}

/** The badge contains display-only fields, not independent actions. Keep the
 * complete current values readable in a single accessibility node rather than
 * a separate changing text node for each position/name/lap/gap/speed field. */
internal fun onboardBadgeDescription(number: String, name: String, position: Int?,
    lapClock: String?, gap: String?, speed: String?, sectors: List<SectorCell?>?): String = buildString {
    append("Driver $number, $name.")
    position?.let { append(" Position $it.") }
    lapClock?.let { if (it == "PIT") append(" In pit.") else append(" Lap time $it.") }
    gap?.let { append(" Gap $it.") }
    speed?.let { append(if (it == "--") " Speed unavailable." else " Speed $it.") }
    sectors?.take(3)?.forEachIndexed { index, sector ->
        val pace = when (sector?.pace) {
            Pace.PURPLE -> "session best"
            Pace.GREEN -> "personal best"
            Pace.YELLOW -> "completed"
            Pace.NONE, null -> null
        }
        if (pace != null) append(" Sector ${index + 1}, $pace.")
    }
}

@Composable
internal fun OnboardBadgeContent(
    number: String, shownName: String, position: Int?, lapClock: Pair<String, Color>?,
    gapText: String?, speedText: String?, sectorData: List<SectorCell?>?,
    team: Color, scale: Float, compact: Boolean, opacity: Float, modifier: Modifier = Modifier,
    showSectors: Boolean = true,
    bakedRole:String?=null,
) {
    val summary = remember(number, shownName, position, lapClock?.first, gapText, speedText, sectorData) {
        onboardBadgeDescription(number, shownName, position, lapClock?.first, gapText, speedText, sectorData)
    }
    val font = (if (compact) 10f else 13f) * scale / SpeedReadoutScale.DEFAULT
    val miniFont = font * (if (compact) 0.82f else 0.88f)
    val gap = if (compact) 2.dp else 5.dp
    // A new lap tenth changes text, not the type styles of six labels.
    val positionStyle = remember(miniFont) {
        digits.copy(color = Color.Black, fontSize = miniFont.sp, fontWeight = FontWeight.Bold)
    }
    val nameStyle = remember(font) { digits.copy(fontSize = font.sp, fontWeight = FontWeight.Bold) }
    val numberStyle = remember(nameStyle, team) { nameStyle.copy(color = team) }
    val speedStyle = remember(miniFont) { digits.copy(fontSize = miniFont.sp) }
    val gapStyle = remember(compact, miniFont) {
        digits.copy(fontSize = (if (compact) miniFont * 0.78f else miniFont).sp,
            color = Color.White.copy(alpha = 0.8f))
    }
    // Local badges can update at 10 Hz for each onboard. Construct the
    // revision payload only for the Cast recorder that consumes it.
    val visual = if (bakedRole != null && LocalBakedViewerRevisions.current != null) {
        val expected = buildMap<String, String> {
            position?.let { put("position", it.toString()) }
            put("number", number)
            put("name", shownName)
            lapClock?.let { put("lap", it.first) }
            gapText?.let { put("gap", it) }
            speedText?.let { put("speed", it) }
        }
        rememberBakedVisualOwner(bakedRole, listOf(number, shownName, position, lapClock, gapText, speedText,
            sectorData?.take(3)?.map { it?.pace }, team, scale, compact, opacity, showSectors, font, miniFont, gap), expected)
    } else null
    Column(
        modifier.bakedVisualOwner(visual).clearAndSetSemantics { contentDescription = summary }
            .clip(RoundedCornerShape(5.dp * scale))
            .background(Color.Black.copy(alpha = opacity))
            .padding(horizontal = (if (compact) 3f else 6f).dp * scale,
                vertical = (if (compact) 2f else 4f).dp * scale)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp * scale).height((font + 3f).dp)
                .background(team))
            Spacer(Modifier.width(gap))
            position?.let { pos ->
                BakedTrackedText(visual,"position","$pos", style = positionStyle,
                    maxLines = 1, modifier = Modifier.background(Color.White, RoundedCornerShape(2.dp))
                        .padding(horizontal = 2.dp * scale))
                Spacer(Modifier.width(gap))
            }
            BakedTrackedText(visual,"number",number, style = numberStyle, maxLines = 1)
            Spacer(Modifier.width(gap))
            BakedTrackedText(visual,"name",shownName, style = nameStyle, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(gap))
            lapClock?.let { (value, colour) ->
                val lapStyle = remember(speedStyle, colour) { speedStyle.copy(color = colour) }
                BakedTrackedText(visual,"lap",value, style = lapStyle,
                    maxLines = 1)
                Spacer(Modifier.width(gap))
            }
            gapText?.let { value ->
                BakedTrackedText(visual,"gap",value, style = gapStyle, maxLines = 1)
                Spacer(Modifier.width(gap))
            }
            speedText?.let { value ->
                BakedTrackedText(visual,"speed",value, style = speedStyle, maxLines = 1)
            }
        }
        // Three genuine timing-sector colours: yellow, personal-best green, session-best
        // purple. No invented sector values or animation on missing timing data.
        if (showSectors) OnboardSectors(
            sectorData?.getOrNull(0)?.pace, sectorData?.getOrNull(1)?.pace, sectorData?.getOrNull(2)?.pace,
            compact, scale)
    }
}

// Stable inputs keep this drawing out of lap-clock and speed updates.
// A single draw replaces a weighted Row and three clipped layers per driver.
@Composable
private fun OnboardSectors(first: Pace?, second: Pace?, third: Pace?, compact: Boolean, scale: Float) {
    Canvas(Modifier.fillMaxWidth().padding(top = 3.dp * scale)
        .height((if (compact) 2.5f else 4f).dp * scale)) {
        val gap = (3.dp * scale).roundToPx().toFloat()
        val bar = (size.width - 2f * gap) / 3f
        if (bar <= 0f || size.height <= 0f) return@Canvas
        val radius = CornerRadius(minOf(2.dp.toPx(), bar / 2, size.height / 2))
        repeat(3) { index ->
            val offset = if (layoutDirection == LayoutDirection.Rtl) 2-index else index
            val pace = when (index) { 0 -> first; 1 -> second; else -> third }
            drawRoundRect(pace?.color() ?: SECTOR_EMPTY, Offset(offset * (bar + gap), 0f),
                Size(bar, size.height), radius)
        }
    }
}
