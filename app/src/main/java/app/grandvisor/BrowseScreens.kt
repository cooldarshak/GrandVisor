package app.grandvisor

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.findViewTreeLifecycleOwner
import app.grandvisor.scene.rememberBakedRole
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.ExperimentalMaterial3Api
import app.grandvisor.scene.bakedVisual

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import coil.request.ImageRequest
import coil.request.CachePolicy
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.key
import coil.imageLoader
import kotlinx.coroutines.delay
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.semantics.liveRegion
import java.util.Locale

private val Grayscale = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
private val SidePadding = 20.dp

/** Balance browsing section gaps on narrow portrait screens. */
@Composable
private fun BrowseSectionGap() {
    val config = LocalConfiguration.current
    val portrait = config.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    Spacer(Modifier.height(BrowseLayoutPolicy.sectionGapDp(portrait, config.screenWidthDp.toFloat()).dp))
}

// Pieces.

/** Material 3 action semantics and shared feedback on mobile and TV. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrimaryButton(
    text: String,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selection: Boolean = false,
    onClick: () -> Unit,
) {
    val feedback = if (enabled) rememberControlFeedback() else null
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        Button(
            onClick = {
                feedback?.acknowledge()
                onClick()
            }, enabled = enabled,
            modifier = modifier.tvFocusRing().heightIn(min = 56.dp)
                .controlFeedback(feedback, selection, 28.dp).finish(28.dp),
            shape = controlShape(28.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = UiInk.accent, contentColor = UiInk.onAccent,
                disabledContainerColor = UiInk.surfaceHigh, disabledContentColor = UiInk.tertiary,
            ),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
            elevation = ButtonDefaults.buttonElevation(defaultElevation = 2.dp, pressedElevation = 0.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp).matrixGlyph())
                Spacer(Modifier.width(8.dp))
            }
            Text(text, style = UiType.headline.copy(color = LocalContentColor.current))
        }
    }
}

/** Tonal actions stay readable above race artwork without competing with video. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val feedback = rememberControlFeedback()
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        FilledTonalButton(
            onClick = {
                feedback?.acknowledge()
                onClick()
            },
            modifier = modifier.tvFocusRing().heightIn(min = 56.dp).controlFeedback(feedback, radius = 28.dp).finish(28.dp),
            shape = controlShape(28.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
        ) { Text(text, style = UiType.headline) }
    }
}

/** A minimum 48dp, semantic icon action with TV D-pad focus feedback. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlyphButton(
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier,
    backdrop: Float = 1f,
    selected: Boolean = false,
    action: Boolean = false,
    selection: Boolean = false,
    onClick: () -> Unit,
) {
    val foreground = when {
        selected -> UiInk.selection
        action -> UiInk.onAccent
        else -> UiInk.primary
    }
    val background = when {
        selected -> UiInk.selectedSurface
        action -> UiInk.accent
        else -> UiInk.surface.copy(alpha = 0.82f + 0.18f * backdrop.coerceIn(0f, 1f))
    }
    val role = rememberBakedRole("glyph-button")
    val feedback = rememberControlFeedback()
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        FilledTonalIconButton(
            onClick = {
                feedback?.acknowledge()
                onClick()
            },
            modifier = modifier.tvFocusRing().size(48.dp)
                .bakedVisual(role, listOf(icon, description, background, foreground))
                .controlFeedback(feedback, selection, 24.dp).finish(24.dp),
            shape = controlShape(),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = background,
                contentColor = foreground,
            ),
        ) {
            Icon(icon, contentDescription = description, modifier = Modifier.size(22.dp).matrixGlyph())
        }
    }
}

/** Red dot and the word, no badge box. */
@Composable
fun LiveMark(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(UiInk.live))
        Spacer(Modifier.width(6.dp))
        Text("LIVE", style = UiType.caption.copy(color = UiInk.primary, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold))
    }
}

/** 16:9 artwork with its title and one line under it. */
@Composable
private fun ArtCard(
    image: String?,
    title: String,
    subtitle: String?,
    width: Dp,
    live: Boolean = false,
    dimmed: Boolean = false,
    /** Not started yet: gray artwork, faded, and nothing to tap. */
    upcoming: Boolean = false,
    /** How much has been watched, 0..1, drawn as a bar along the artwork's foot. */
    progress: Float? = null,
    /** Set when tapping the card opens a page whose artwork this image grows into. */
    artKey: String? = null,
    onClick: () -> Unit,
) {
    val config = LocalConfiguration.current
    val portrait = config.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    val fontScale = LocalDensity.current.fontScale
    val compactPortrait = BrowseLayoutPolicy.compactPortrait(
        portrait, config.screenWidthDp.toFloat(),
    ) && fontScale < 1.75f
    val artwork = rememberCardArtwork(image, width - 16.dp, 640, 360)
    Column(
        Modifier
            .width(width)
            .pressable(enabled = !upcoming, onClick = onClick)
            .then(if (dimmed || upcoming) Modifier.graphicsLayer { alpha = 0.55f } else Modifier)
            .clip(controlShape(if (compactPortrait) 20.dp else 24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .panelFinish(if (compactPortrait) 20.dp else 24.dp)
            .padding(8.dp)
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).sharedArt(artKey, cornerRadius = 18).clip(controlShape(18.dp)).background(UiInk.surface)) {
            AsyncImage(
                model = artwork,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                colorFilter = if (upcoming) Grayscale else null,
                modifier = Modifier.fillMaxSize(),
            )
            if (live) LiveMark(Modifier.align(Alignment.TopStart).padding(10.dp))
            progress?.let { done ->
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(10.dp)
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White.copy(alpha = 0.3f))
                ) {
                    Box(Modifier.fillMaxWidth(done.coerceIn(0f, 1f)).fillMaxHeight().background(Color.White))
                }
            }
        }
        Spacer(Modifier.height(if (compactPortrait) 7.dp else 8.dp))
        Text(title, style = UiType.headline,
            maxLines = BrowseLayoutPolicy.cardTitleMaxLines(portrait, config.screenWidthDp.toFloat()),
            overflow = TextOverflow.Ellipsis)
        if (!subtitle.isNullOrEmpty()) {
            Text(subtitle, style = UiType.footnote,
                maxLines = BrowseLayoutPolicy.cardSubtitleMaxLines(portrait, config.screenWidthDp.toFloat(), fontScale),
                overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * A titled horizontal row. Card width leaves the next card peeking, so the row reads as
 * scrollable. Its scroll position is kept on the app state, so coming back to the page finds it
 * where it was (and a card's artwork can shrink back into it).
 */
@Composable
private fun <T> Shelf(
    app: AppState,
    title: String,
    items: List<T>,
    /** Names the row's kept scroll position; rows on different pages can share a title. */
    key: String = title,
    /** Portrait artwork, for shows and documentaries: more to a row. */
    posters: Boolean = false,
    /** A link by the title, such as View all. */
    action: Pair<String, () -> Unit>? = null,
    itemKey: ((T) -> Any)? = null,
    card: @Composable (T, Dp) -> Unit,
) {
    if (items.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Width is the real viewport; only compact portrait uses multiple smaller cards.
        val compactPortrait = BrowseLayoutPolicy.compactPortrait(
            LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT,
            maxWidth.value,
        )
        val cardWidth = BrowseLayoutPolicy.cardWidthDp(
            maxWidth.value, posters, LocalDensity.current.fontScale, portrait = compactPortrait).dp
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = SidePadding, end = SidePadding, bottom = 12.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(title, style = if (compactPortrait)
                    UiType.headline.copy(fontSize = 19.sp, lineHeight = 24.sp) else UiType.title2,
                    modifier = Modifier.weight(1f))
                action?.let { (label, onClick) -> HeaderAction(label, onClick) }
            }
            LazyRow(
                state = app.rowState(key),
                contentPadding = PaddingValues(horizontal = SidePadding),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(items, key = itemKey) { card(it, cardWidth) }
            }
        }
    }
}

/**
 * The bar across the top of a page. Clear at rest, so its buttons float over the artwork; it
 * fills in dark and translucent as the page scrolls ([fill], 0..1), and the page [title] fades in
 * once the page's own big title has gone under it ([titleIn]). Content scrolling beneath stays
 * faintly visible through it. Modeled on Apple's TV app.
 */
@Composable
internal fun TopBar(
    title: String,
    fill: () -> Float,
    titleIn: () -> Float,
    leading: (@Composable (backdrop: Float) -> Unit)? = null,
    trailing: (@Composable (backdrop: Float) -> Unit)? = null,
    /**
     * The page under the bar, marked with [underTopBar]. It starts above the bar's buttons, so a
     * remote's down arrow finds nothing below them unless it's told where to go.
     */
    below: FocusRequester? = null,
    brandTitle: Boolean = false,
) {
    val surface = UiInk.background
    Box(
        Modifier
            .fillMaxWidth()
            .focusProperties { if (below != null) down = below }
            .drawBehind { drawRect(surface.copy(alpha = 0.97f * fill())) }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .height(BrowseLayoutPolicy.topBarHeightDp(LocalDensity.current.fontScale).dp)
            .padding(horizontal = 12.dp)
    ) {
        if (brandTitle) {
            // Reserve the actual width of the action buttons first. The
            // wordmark gets the remaining width, even on a narrow phone.
            Row(Modifier.fillMaxWidth().align(Alignment.Center),
                verticalAlignment = Alignment.CenterVertically) {
                leading?.invoke(1f - fill())
                GrandVisorWordmark(Modifier.weight(1f).padding(end = 8.dp),
                    height = 28.dp, maxWidth = 210.dp)
                trailing?.invoke(1f - fill())
            }
        } else {
            leading?.let { Box(Modifier.align(Alignment.CenterStart)) { it(1f - fill()) } }
            Text(
                title,
                style = UiType.headline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 56.dp)
                    .graphicsLayer { alpha = titleIn() },
            )
            trailing?.let { Box(Modifier.align(Alignment.CenterEnd)) { it(1f - fill()) } }
        }
    }
}

/** The scrolling page a [TopBar] lies over: where the remote's down arrow goes from the bar. */
internal fun Modifier.underTopBar(requester: FocusRequester) = focusRequester(requester).focusGroup()

/**
 * A page led by artwork, after Apple's TV app: the artwork stays put while the page scrolls up
 * over it, darkening as it goes, and the top bar forms out of nothing as you scroll. [artKey]
 * links the artwork to the card it was opened from, so one grows into the other.
 */
@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun ArtPage(
    image: String?,
    artKey: String?,
    title: String,
    listState: LazyListState,
    leading: (@Composable (backdrop: Float) -> Unit)? = null,
    trailing: (@Composable (backdrop: Float) -> Unit)? = null,
    /** In place of the one image: artwork that changes, as on home's carousel. */
    backdrop: (@Composable () -> Unit)? = null,
    /** In place of [hero]'s column: the whole hero area, for content that fills it. */
    heroBox: (@Composable BoxScope.() -> Unit)? = null,
    tvHeaderFocus: FocusRequester? = null,
    brandTitle: Boolean = false,
    hero: @Composable ColumnScope.() -> Unit = {},
    rows: LazyListScope.() -> Unit,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val reducedMotion = LocalReduceMotion.current
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val page = remember { FocusRequester() }
    BoxWithConstraints(Modifier.fillMaxSize().background(UiInk.background)) {
        val compactPortrait = BrowseLayoutPolicy.compactPortrait(
            LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT,
            maxWidth.value,
        )
        val heroHeight = BrowseLayoutPolicy.heroHeightDp(
            maxWidth.value, screenHeight.value, density.fontScale, portrait = compactPortrait).dp
        val heroPx = with(density) { heroHeight.toPx() }
        // How far the page has scrolled, capped once the artwork is fully covered.
        val scrolled by remember(listState, heroPx) {
            derivedStateOf {
                if (listState.firstVisibleItemIndex > 0) heroPx
                else listState.firstVisibleItemScrollOffset.toFloat().coerceAtMost(heroPx)
            }
        }

        Box(Modifier.fillMaxWidth().height(heroHeight)) {
            if (backdrop != null) backdrop()
            else AsyncImage(
                // The card's smaller image, already in memory, stands in until this size loads.
                model = remember(context, image, reducedMotion) {
                    ImageRequest.Builder(context)
                        .data(F1TvApi.picture(image, 1920, 1080))
                        // Full-size hero belongs to the visible painter, not the global memory cache.
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .placeholderMemoryCacheKey(F1TvApi.picture(image, 640, 360))
                        .crossfade(if (reducedMotion) 0 else Motion.BROWSE_FADE_MS)
                        .build()
                },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().sharedArt(artKey),
            )
            Box(
                Modifier.fillMaxSize().background(
                    if (compactPortrait) Brush.verticalGradient(
                        // Poster art already contains lettering that must not fight the title.
                        0f to Color.Black.copy(alpha = 0.24f),
                        0.22f to Color.Black.copy(alpha = 0.58f),
                        0.6f to UiInk.background.copy(alpha = 0.82f),
                        1f to UiInk.background,
                    ) else Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.35f),
                        0.25f to Color.Transparent,
                        0.5f to UiInk.background.copy(alpha = 0.10f),
                        0.75f to UiInk.background.copy(alpha = 0.89f),
                        1f to UiInk.background,
                    )
                )
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(0f to Color.Black.copy(alpha = 0.45f), 0.6f to Color.Transparent)
                )
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 0.75f * (scrolled / heroPx) }
                    .background(UiInk.background)
            )
        }

        val listArea = if (tvHeaderFocus == null) Modifier else Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(top = BrowseLayoutPolicy.topBarHeightDp(density.fontScale).dp)
            .focusProperties {
                exit = { direction ->
                    if (direction == FocusDirection.Up) tvHeaderFocus else FocusRequester.Default
                }
            }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().then(listArea).underTopBar(page),
            contentPadding = PaddingValues(bottom = 40.dp),
        ) {
            item {
                Box(Modifier.fillMaxWidth().height(heroHeight)) {
                    if (heroBox != null) heroBox()
                    else Column(
                        Modifier.align(Alignment.BottomStart).padding(horizontal = SidePadding, vertical = 8.dp).widthIn(max = 560.dp),
                        content = hero,
                    )
                }
            }
            rows()
        }

        TopBar(
            title = title,
            fill = { if (tvHeaderFocus != null) 1f else ((scrolled - heroPx * 0.35f) / (heroPx * 0.35f)).coerceIn(0f, 1f) },
            titleIn = { if (tvHeaderFocus != null) 1f else ((scrolled - heroPx * 0.62f) / (heroPx * 0.2f)).coerceIn(0f, 1f) },
            leading = leading,
            trailing = trailing,
            below = page,
            brandTitle = brandTitle,
        )
    }
}

/** The activity can stay alive while the user changes time zones.
 * Share a single observer between schedule rows and weekend cards. */
@Composable
private fun rememberWeekendDates(): DateTimeFormatter {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    var zone by remember(context) { mutableStateOf(ZoneId.systemDefault()) }
    DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                zone = ZoneId.systemDefault()
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(context, receiver,
            android.content.IntentFilter(android.content.Intent.ACTION_TIMEZONE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        zone = ZoneId.systemDefault()
        onDispose { context.unregisterReceiver(receiver) }
    }
    return remember(locale, zone) { DateTimeFormatter.ofPattern("MMM d", locale).withZone(zone) }
}

private fun DateTimeFormatter.dates(w: WeekendInfo): String {
    fun day(ms: Long) = format(java.time.Instant.ofEpochMilli(ms))
    return "${day(w.startMs)} – ${day(w.endMs)}"
}

/**
 * A weekend's schedule as F1 TV lays it out: a column per day, each event with its start time,
 * a live mark while it runs, or a replay mark once it can be watched. Tapping one plays it.
 */
@Composable
private fun WeekendSchedule(
    app: AppState,
    weekend: WeekendInfo,
    dates: DateTimeFormatter,
    events: List<CatalogItem>,
    sessions: List<CatalogItem>,
    title: String,
    action: Pair<String, () -> Unit>? = null,
) {
    val locale = dates.locale
    val zone = requireNotNull(dates.zone)
    fun date(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val days = remember(events, zone) {
        events.filter { it.startMs > 0 }.groupBy { date(it.startMs) }.toList()
    }
    if (days.isEmpty()) return
    val state = rememberScrollState()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 12.dp
        val perRow = when {
            maxWidth >= 1000.dp -> 4f
            maxWidth >= 600.dp -> 3.12f
            else -> 1.2f
        }.coerceAtMost(days.size.toFloat())
        val dayWidth = ((maxWidth - SidePadding * 2 - gap * (perRow.toInt() - 1).coerceAtLeast(0)) / perRow).coerceAtLeast(225.dp)
        // Opens with the day to watch first in the row.
        LaunchedEffect(weekend.meetingKey, perRow, days, zone) {
            if (state.value == 0) {
                val now = System.currentTimeMillis()
                val starts = events.filter { it.startMs > 0 }.map { it.startMs }
                val inWeekend = now in (starts.min() - DAY_MS)..(starts.max() + DAY_MS)
                val today = if (inWeekend) days.indexOfFirst { it.first == date(now) } else -1
                val first = scheduleDayToOpen(days.map { it.second }, today, now, sessions.map { it.contentId }.toSet()) { app.history[it]?.finished == true }
                if (first > 0) state.scrollTo(with(density) { ((dayWidth + gap) * first).roundToPx() })
            }
        }
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = SidePadding, end = SidePadding, bottom = 8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(title, style = UiType.title2, modifier = Modifier.weight(1f))
                action?.let { (label, onClick) -> HeaderAction(label, onClick) }
            }
            // Every day is laid out, not just the visible ones, so the row keeps the tallest day's height while scrolling.
            Row(
                Modifier.horizontalScroll(state).padding(horizontal = SidePadding),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                days.forEach { (day, list) ->
                    Column(Modifier.width(dayWidth)) {
                        Text(day.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, locale).uppercase(locale), style = UiType.footnote.copy(color = UiInk.primary, fontWeight = FontWeight.Bold), modifier = Modifier.padding(top = 2.dp, bottom = 4.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(UiInk.tertiary))
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            list.forEach { ScheduleRow(app, it, zone, locale) }
                        }
                    }
                }
            }
        }
    }
}

/** The link beside a row's title: white with an arrow, so it reads as something to tap. */
@Composable
private fun HeaderAction(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.tvFocusRing().heightIn(min = 48.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = UiInk.primary),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(label, style = UiType.headline)
        Icon(Icons.Rounded.ChevronRight, contentDescription = null,
            modifier = Modifier.size(22.dp).matrixGlyph())
    }
}

/** One event as a button, the way F1 TV draws them: series tab, title, then its time or how to watch. */
@Composable
private fun ScheduleRow(app: AppState, item: CatalogItem, zone: java.time.ZoneId, locale: java.util.Locale) {
    // Ended but not up as a replay yet: still its time, and a tap says so.
    val playable = item.live || (!item.upcoming && item.kind != "LIVE_EVENT")
    val time = remember(item.startMs, zone, locale) {
        java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
            .withLocale(locale).withZone(zone).format(java.time.Instant.ofEpochMilli(item.startMs))
    }
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .heightIn(min = 68.dp)
            .pressable {
                when {
                    playable -> app.watch(item)
                    item.upcoming -> Toast.makeText(context, "${item.title} starts at $time.", Toast.LENGTH_SHORT).show()
                    else -> Toast.makeText(context, "The ${item.title} replay isn't up yet.", Toast.LENGTH_SHORT).show()
                }
            }
            .clip(RoundedCornerShape(18.dp))
            .background(if (playable) MaterialTheme.colorScheme.surfaceContainerHigh
                else MaterialTheme.colorScheme.surfaceContainerLow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The F1 tab, live semantic red and the original session/time remain.
        Box(Modifier.width(4.dp).fillMaxHeight()
            .background(if (playable) ScheduleRed else UiInk.tertiary))
        Box(
            Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp)
                .size(42.dp).clip(RoundedCornerShape(14.dp))
                .background(if (playable) ScheduleTab else UiInk.surfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text("F1", style = UiType.subhead.copy(color = if (playable) Color.White else UiInk.primary,
                fontWeight = FontWeight.Bold))
        }
        Text(
            item.title,
            style = UiType.subhead.copy(
                color = if (playable) UiInk.primary else UiInk.secondary,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 14.dp, vertical = 12.dp),
        )
        Box(Modifier.padding(end = 14.dp), contentAlignment = Alignment.Center) {
            when {
                item.live -> LiveMark()
                playable -> Icon(Icons.Rounded.Replay, contentDescription = "Watch",
                    tint = UiInk.primary, modifier = Modifier.size(22.dp).matrixGlyph())
                else -> Text(time, style = UiType.footnote.copy(color = UiInk.secondary,
                    fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

private val ScheduleRed = Color(0xFFE10600)
private val ScheduleTab = Color(0xFF8A0F0A)
private val ScheduleReady = Color(0xFF3A3A3C)

private const val DAY_MS = 24 * 60 * 60 * 1000L

private fun roundLabel(w: WeekendInfo) = w.round?.let { "Round $it" } ?: "Testing"

/** When it runs and how long, or just when for one that hasn't started. */
private fun sessionLine(item: CatalogItem) =
    if (item.upcoming) item.subtitle.orEmpty()
    else listOfNotNull(item.subtitle, duration(item.durationSec)).joinToString(" · ")

private fun duration(seconds: Int): String? {
    if (seconds <= 0) return null
    val m = seconds / 60
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
}

// Screens.

@Composable
internal fun LoginProgress(app: AppState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Checking your F1 TV account…", style = UiType.subhead)
            SecondaryButton("Cancel", onClick = app::cancelLogin)
        }
    }
}

@Composable
fun SignInScreen(app: AppState) {
    var useToken by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(UiInk.background)) {
        AsyncImage(
            model = F1TvApi.picture(app.featuredWeekend()?.image, 1920, 1080),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.7f },
        )
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.3f to Color.Transparent, 0.85f to UiInk.background)))
        Column(
            Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(SidePadding).widthIn(max = 480.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GrandVisorWordmark(fullLogo = true, height = 64.dp)
            Text("Every feed of every session, arranged the way you want. Sign in with your F1 TV account.", style = UiType.subhead)
            Spacer(Modifier.height(8.dp))
            if (app.canRetryLogin) {
                PrimaryButton("Retry", modifier = Modifier.fillMaxWidth(), enabled = !app.busy, onClick = app::retryLogin)
                SecondaryButton("Sign in again", Modifier.fillMaxWidth(), onClick = app::startLogin)
            } else {
                PrimaryButton("Sign in", modifier = Modifier.fillMaxWidth(), enabled = !app.busy, onClick = app::startLogin)
            }
            SecondaryButton("Receive from phone", Modifier.fillMaxWidth(), onClick = app::openTvReceiver)
            if (useToken) {
                OutlinedTextField(
                    value = app.pastedToken,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    onValueChange = { app.pastedToken = it },
                    placeholder = { Text("Subscription token", style = UiType.body.copy(color = UiInk.tertiary)) },
                    singleLine = true,
                    textStyle = UiType.body,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF168BFF),
                        unfocusedBorderColor = UiInk.surfaceHigh,
                        cursorColor = UiInk.primary,
                    ),
                    modifier = Modifier.fillMaxWidth().tvFocusRing(),
                )
                SecondaryButton("Use token", Modifier.fillMaxWidth(), onClick = app::usePastedToken)
            } else {
                Text(
                    "Use a token instead",
                    style = UiType.subhead,
                    modifier = Modifier.pressable { useToken = true }.padding(vertical = 8.dp),
                )
            }
            app.message?.let { message ->
                Text(message, style = UiType.footnote.copy(color = UiInk.live),
                    modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun HomeScreen(app: AppState, focusHeaderOnEntry: () -> Boolean) {
    val dayFormat = rememberWeekendDates()
    val configuration = LocalConfiguration.current
    val fontScale = LocalDensity.current.fontScale
    LaunchedEffect(configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp, fontScale) {
        val portrait = configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        android.util.Log.i("PitwallBrowse", "HOME_GEOMETRY portrait=$portrait " +
            "widthDp=${configuration.screenWidthDp} heightDp=${configuration.screenHeightDp} " +
            "fontScale=$fontScale cardDp=" +
            BrowseLayoutPolicy.cardWidthDp(configuration.screenWidthDp.toFloat(), false, fontScale, portrait) +
            " heroDp=" + BrowseLayoutPolicy.heroHeightDp(configuration.screenWidthDp.toFloat(),
                configuration.screenHeightDp.toFloat(), fontScale, portrait))
    }
    val headerFocus = remember { FocusRequester() }
    val now = System.currentTimeMillis()
    val latest = app.latestWeekend(now)
    val latestContent = latest?.let { app.weekendContent[it.meetingKey] }
    val upcoming = app.weekends.filter { it.startMs > now }
    val suggestions = app.suggestions(now).ifEmpty {
        listOfNotNull(app.featuredWeekend(now)?.let { Pick("${roundLabel(it)} · ${dayFormat.dates(it)}", weekend = it) })
    }
    val raceDay = suggestions.firstOrNull { pick ->
        val weekend = pick.weekend
        weekend != null && (weekend.startMs > now || (app.nextSession(weekend)?.startMs ?: 0L) > now)
    }
    val picks = if (raceDay != null && suggestions.firstOrNull()?.item?.live != true)
        listOf(raceDay) + suggestions.filterNot { it == raceDay } else suggestions
    val count = picks.size
    val reducedMotion = LocalReduceMotion.current
    // Endless both ways: the pager starts among many copies of the picks. A new first pick (a
    // session going live) starts it over, so that's what shows even if the count stays the same.
    val pager = key(count, picks.firstOrNull()?.item?.contentId, picks.firstOrNull()?.weekend?.meetingKey) {
        rememberPagerState(initialPage = if (count > 1) count * 500 else 0) {
            if (count > 1) count * 1000 else count
        }
    }
    val dragged by pager.interactionSource.collectIsDraggedAsState()
    // A remote on one of the slide's buttons: turning would take the button away from under it.
    var heroFocused by remember { mutableStateOf(false) }
    val hostView = LocalView.current
    val lifecycle = remember(hostView) { hostView.findViewTreeLifecycleOwner()?.lifecycle }
    val state = lifecycle?.currentStateFlow?.collectAsState()?.value
    val homeVisible = (app.browsing || app.tiles.isEmpty()) &&
        (state == null || state.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
    val heroVisible by remember(app.homeList) {
        derivedStateOf { app.homeList.layoutInfo.visibleItemsInfo.any { it.key == "home-hero" } }
    }
    val carouselMayWork = homeVisible && heroVisible && (!app.isTv || !app.homeList.isScrollInProgress)
    // Turns on its own, and waits a full turn again after you swipe.
    LaunchedEffect(pager, pager.settledPage, dragged, heroFocused, reducedMotion, carouselMayWork) {
        // The automatic carousel is nonessential movement. Android's Remove
        // Animations setting disables it without hiding any F1 session cards.
        if (!carouselMayWork || count < 2 || dragged || heroFocused || reducedMotion) return@LaunchedEffect
        delay(CAROUSEL_MS)
        pager.animateScrollToPage(pager.currentPage + 1, animationSpec = tween(Motion.BROWSE_NAV_MS * 2, easing = EaseOut))
    }
    // Keep the selected slide and immediate neighbours warm, rather than
    // decoding EVERY 1920x1080 carousel image into cache when Home opens.
    // HomeArtwork uses the cached 640x360 image while loading its larger artwork.
    val context = LocalContext.current
    LaunchedEffect(picks, pager.settledPage, carouselMayWork) {
        if (!carouselMayWork) return@LaunchedEffect
        // A LaunchedEffect owns the actual image requests, not just enqueue calls.
        // On viewer entry/page changes, cancellation propagates to all prefetches.
        // Let the visible hero finish its first layout before starting
        // optional neighbours. Request construction belongs off the UI thread.
        androidx.compose.runtime.withFrameNanos { }
        val settled = pager.settledPage
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            carouselPrefetchIndices(settled, picks.size).forEach { index ->
                F1TvApi.picture(pickImage(picks[index]), 640, 360)?.let { image ->
                    launch {
                        context.imageLoader.execute(ImageRequest.Builder(context).data(image).size(640, 360).build())
                    }
                }
            }
        }
    }

    val contentFocus = remember { FocusRequester() }
    BoxWithConstraints(Modifier.fillMaxSize().background(UiInk.background)
        .windowInsetsPadding(WindowInsets.safeDrawing)) {
        val wide = maxWidth >= 700.dp
        Column(Modifier.fillMaxSize()) {
            if (app.isTv) {
                HomeHeader(app, headerFocus, Modifier.focusProperties { down = contentFocus })
                // BoxWithConstraints attaches the header in this subcomposition.
                LaunchedEffect(headerFocus) {
                    if (focusHeaderOnEntry()) headerFocus.requestFocus()
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().focusProperties {
                    exit = { direction ->
                        if (app.isTv && direction == FocusDirection.Up) headerFocus else FocusRequester.Default
                    }
                }.underTopBar(contentFocus),
                state = app.homeList,
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (!app.isTv) item(key = "home-header") {
                    HomeHeader(app, headerFocus, wordmarkMotion = Modifier.graphicsLayer {
                        val fraction = if (reducedMotion) 0f else if (app.homeList.firstVisibleItemIndex > 0) 1f
                            else (app.homeList.firstVisibleItemScrollOffset / 60.dp.toPx()).coerceIn(0f, 1f)
                        val scale = 1f - fraction * 0.3f
                        scaleX = scale
                        scaleY = scale
                        alpha = 1f - fraction
                        transformOrigin = TransformOrigin(0f, 0.5f)
                    })
                }
                if (count > 0) item(key = "home-hero", contentType = "home-hero") {
                    Column(Modifier.padding(horizontal = SidePadding)) {
                        HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().onFocusChanged {
                            heroFocused = it.hasFocus
                        }) { index ->
                            val pick = picks[index.mod(count)]
                            val shape = controlShape(28.dp)
                            if (wide) {
                                Row(Modifier.fillMaxWidth().clip(shape).background(UiInk.surface).panelFinish(28.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).padding(24.dp)) { PickHero(app, pick) }
                                    HomeArtwork(pick, Modifier.weight(1f).height(250.dp)
                                        .clip(RoundedCornerShape(topStart = 30.dp, bottomStart = 30.dp)))
                                }
                            } else {
                                Column(Modifier.fillMaxWidth().clip(shape).background(UiInk.surface).panelFinish(28.dp)) {
                                    HomeArtwork(pick, Modifier.fillMaxWidth().aspectRatio(2.25f)
                                        .clip(RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 30.dp)))
                                    Column(Modifier.padding(16.dp)) { PickHero(app, pick) }
                                }
                            }
                        }
                        if (count > 1) PageDots(count, pager, Modifier.padding(top = 8.dp))
                    }
                }
                app.homeError?.let { error ->
                    item {
                        Column(Modifier.padding(SidePadding)) {
                            Text(error, style = UiType.subhead)
                            Spacer(Modifier.height(12.dp))
                            SecondaryButton("Try again", onClick = app::loadHome)
                        }
                    }
                }

                fun continueWatching() {
                    app.recents.toList().takeIf { it.isNotEmpty() && app.tiles.isEmpty() }?.let { recents ->
                        item {
                            Shelf(app, "Continue watching", recents, key = "home-resume", itemKey = { it.contentId }) { saved, width ->
                                val left = (saved.durationMs - saved.positionMs).coerceAtLeast(0) / 1000
                                val weekend = saved.title.substringBefore(" · ")
                                Box(Modifier.width(width)) {
                                    ArtCard(
                                        saved.image,
                                        saved.title.substringAfter(" · "),
                                        if (saved.live) "$weekend · Live"
                                        else "$weekend · " + (if (left >= 3600) "${left / 3600}h ${left / 60 % 60}m left" else "${left / 60}m left"),
                                        width,
                                        live = saved.live,
                                        progress = if (saved.live || saved.durationMs <= 0) null else saved.positionMs.toFloat() / saved.durationMs,
                                        onClick = { app.resumeWatching(saved) },
                                    )
                                    Box(
                                        Modifier.align(Alignment.TopEnd).padding(4.dp).size(48.dp)
                                            .pressable(scaleTo = 1f) { app.removeContinueWatching(saved.contentId) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(Modifier.size(30.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.75f)),
                                            contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.Close, "Remove ${saved.title} from Continue watching",
                                                tint = Color.White, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                            BrowseSectionGap()
                        }
                    }
                }

                item { Spacer(Modifier.height(20.dp)) }

                // The carousel leads with what's live; a row only when there's more than one.
                if (app.liveNow.size > 1) {
                    item {
                        Shelf(app, "Live now", app.liveNow.toList(), key = "home-live") { item, width ->
                            ArtCard(item.image, item.title, item.subtitle, width, live = true) {
                                app.watch(item)
                            }
                        }
                        BrowseSectionGap()
                    }
                }

                // During a live session, getting back to it comes first.
                if (app.liveNow.isNotEmpty()) continueWatching()

                if (latest != null && latestContent != null && latestContent.schedule.isNotEmpty()) {
                    // The weekend's schedule under the carousel, as on F1 TV's home page, until the weekend ends.
                    if (!latestContent.scheduleOver(now)) item {
                        WeekendSchedule(app, latest, dayFormat, latestContent.schedule, latestContent.sessions, latest.name, action = "Weekend" to { app.open(Screen.Weekend(latest)) })
                        BrowseSectionGap()
                    }
                } else if (latest != null && latestContent != null && latestContent.sessions.isNotEmpty()) {
                    item {
                        Shelf(app, latest.name, latestContent.sessions.reversed(), key = "home-sessions-${latest.meetingKey}") { item, width ->
                            ArtCard(item.image, item.title, sessionLine(item), width, live = item.live, upcoming = item.upcoming) {
                                app.watch(item)
                            }
                        }
                        BrowseSectionGap()
                    }
                }

                // F1 TV's own rows, each video once. The weekend's rows come first (its shows, press
                // conferences, F1 Academy), then F1 TV's catch-all row for the weekend.
                val f1Rows = app.homePage?.rows.orEmpty()
                // Once the schedule is gone, its sessions may show in these rows again.
                val shown = latestContent?.takeUnless { it.schedule.isNotEmpty() && it.scheduleOver(now) }?.sessions.orEmpty().map { it.contentId }.toMutableSet()
                fun unique(row: CatalogRow) = row.items.filter { it.pageId != null || shown.add(it.contentId) }
                val weekendRows = f1Rows.filter { r ->
                    r.tag == CatalogRow.WEEKEND || (r.tag != CatalogRow.ARCHIVE && !r.posters && r.items.any { it.meeting.isNotEmpty() && it.meeting == latest?.name })
                }.sortedBy { it.tag == CatalogRow.WEEKEND }
                weekendRows.forEachIndexed { index, row ->
                    val items = unique(row)
                    val title = if (row.tag == CatalogRow.WEEKEND) "More from the weekend" else rowTitle(row.title)
                    item { VideoShelf(app, title, items, key = "home-weekend-${latest?.meetingKey}-$index") }
                }

                if (app.liveNow.isEmpty()) continueWatching()

                item {
                    Shelf(app, "${app.season} season", app.pastWeekends(now), key = "home-season-${app.season}") { w, width ->
                        val key = "card-${w.meetingKey}"
                        ArtCard(w.image, w.name, "${roundLabel(w)} · ${w.place}", width, artKey = key) {
                            app.open(Screen.Weekend(w, key))
                        }
                    }
                    BrowseSectionGap()
                }

                item {
                    Shelf(app, "Coming up", upcoming, key = "home-upcoming-${app.season}") { w, width ->
                        val key = "card-${w.meetingKey}"
                        ArtCard(w.image, w.name, dayFormat.dates(w), width, dimmed = true, artKey = key) {
                            app.open(Screen.Weekend(w, key))
                        }
                    }
                    BrowseSectionGap()
                }

                f1Rows.firstOrNull { it.tag == CatalogRow.ARCHIVE }?.let { row ->
                    val items = unique(row)
                    item { VideoShelf(app, "Popular races from the archive", items, key = "home-archive", action = "View all" to { app.open(Screen.Archive) }) }
                }

                item {
                    SeasonsShelf(app)
                    BrowseSectionGap()
                }

                (f1Rows.filter { it.posters } + f1Rows.filter { !it.posters && it.tag != CatalogRow.ARCHIVE && it !in weekendRows }).forEachIndexed { index, row ->
                    val items = unique(row)
                    item { VideoShelf(app, rowTitle(row.title), items, key = "home-shelf-${row.tag}-$index", posters = row.posters) }
                }
            }
        }
    }
}

@Composable
private fun HomeHeader(
    app: AppState,
    searchFocus: FocusRequester,
    modifier: Modifier = Modifier,
    wordmarkMotion: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = SidePadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(end = 8.dp)) {
            GrandVisorWordmark(wordmarkMotion, height = 24.dp, maxWidth = 164.dp)
        }
        GlyphButton(Icons.Rounded.Search, "Search catalogue", Modifier.focusRequester(searchFocus)) {
            app.open(Screen.Search)
        }
        GlyphButton(Icons.Rounded.Cast, "TV casting") { app.tvCastingMenuOpen = true }
    }
}

internal fun Modifier.tvNavigationFocus(content: FocusRequester, changed:(Boolean)->Unit) =
    focusProperties { right = content }.onFocusChanged { changed(it.hasFocus) }.focusGroup()

@Composable
internal fun BrowseNavigation(
    app: AppState,
    contentFocus: FocusRequester,
    selectedTabFocus: FocusRequester,
    onDockFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = controlShape()
    val recents = app.recents.firstOrNull()
    val reducedMotion = LocalReduceMotion.current
    val actions = listOf(
        Triple("Home", Icons.Rounded.Home, Screen.Home),
        Triple("Calendar", Icons.Rounded.CalendarMonth, Screen.Calendar),
        Triple("Archive", Icons.Rounded.VideoLibrary, Screen.Archive),
        Triple("Settings", Icons.Rounded.Settings, Screen.Settings),
    )
    val currentPage = app.backStack.last()
    val selectedTab = app.backStack.lastOrNull { page -> actions.any { it.third == page } } ?: Screen.Home
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    if (app.isTv) {
        Column(modifier.width(84.dp).tvNavigationFocus(contentFocus, onDockFocusChanged)
            .background(UiInk.surface, shape).border(1.dp, UiInk.outline, shape).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((label, icon, screen) in actions) {
                val chosen = screen == selectedTab
                val ink = if (chosen) UiInk.selection else UiInk.primary
                Column(Modifier.fillMaxWidth().height(58.dp)
                    .tvFocusReceipt(app, label)
                    .then(if (chosen) Modifier.focusRequester(selectedTabFocus) else Modifier)
                    .semantics { selected = chosen; role = Role.Tab }
                    .pressable(scaleTo = 1f, selection = true, feedbackRadius = 18.dp) {
                        if (currentPage == Screen.Home && screen == Screen.Home)
                            scope.launch { app.homeList.scrollToItem(0) }
                        else app.openBrowseTab(screen)
                    }.background(if (chosen) UiInk.selectedSurface else UiInk.surface, controlShape()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    Icon(icon, null, tint = ink, modifier = Modifier.size(21.dp).matrixGlyph())
                    Text(label, style = UiType.caption.copy(color = ink), maxLines = 1)
                }
            }
            if (recents != null && app.tiles.isEmpty())
                GlyphButton(Icons.Rounded.PlayArrow, "Resume ${recents.title}", Modifier.size(48.dp), action = true) {
                    app.resumeWatching(recents)
                }
        }
        return
    }
    Row(modifier.widthIn(max = 470.dp).fillMaxWidth()
        .focusProperties { up = contentFocus }
        .onFocusChanged { onDockFocusChanged(it.hasFocus) }
        .focusGroup(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f).shadow(4.dp, shape).background(UiInk.surface, shape).finish(30.dp)
            .border(1.dp, UiInk.outline.copy(alpha = 0.55f), shape).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            for ((label, icon, screen) in actions) {
                val chosen = screen == selectedTab
                Column(Modifier.weight(1f).then(if (chosen) Modifier.focusRequester(selectedTabFocus) else Modifier)
                    .semantics { selected = chosen; role = Role.Tab }
                    .pressable(scaleTo = 1f, selection = true, feedbackRadius = 26.dp) {
                        if (screen == Screen.Home && currentPage == Screen.Home) scope.launch {
                            if (reducedMotion) app.homeList.scrollToItem(0) else app.homeList.animateScrollToItem(0)
                        } else app.openBrowseTab(screen)
                    }.clip(shape).background(if (chosen) UiInk.selectedSurface else UiInk.surface)
                    .then(if (chosen) Modifier.finish(26.dp) else Modifier)
                    .heightIn(min = 52.dp).padding(vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    val ink = if (chosen) UiInk.selection else UiInk.primary
                    Icon(icon, null, tint = ink, modifier = Modifier.size(19.dp).matrixGlyph())
                    Text(label, style = UiType.caption.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (recents != null && app.tiles.isEmpty()) {
            GlyphButton(Icons.Rounded.PlayArrow, "Resume ${recents.title}", Modifier.size(52.dp), action = true) {
                app.resumeWatching(recents)
            }
        }
    }
}

private const val CAROUSEL_MS = 7_000L

/** F1 TV's row names in the app's sentence case, where they're the usual ones. */
private fun rowTitle(label: String) = when (label) {
    "Shows & Analysis" -> "Shows and analysis"
    "Press Conferences" -> "Press conferences"
    "Live & Replays" -> "Live and replays"
    "From The Archive" -> "From the archive"
    else -> label
}

private fun pickImage(pick: Pick) = pick.item?.image ?: pick.resume?.image ?: pick.weekend?.image

/** A row of F1 TV videos (or, as [posters], its shows and documentaries), and the space after it. */
@Composable
private fun VideoShelf(app: AppState, title: String, items: List<CatalogItem>, key: String = title, posters: Boolean = false, action: Pair<String, () -> Unit>? = null) {
    if (items.isEmpty()) return
    // Provider shelves can repeat an item. Keep identity on ordinary shelves while
    // preserving every occurrence in a shelf with duplicate catalogue IDs.
    val stableKey: ((CatalogItem) -> Any)? = remember(items) {
        val ids = HashSet<Long>(items.size)
        if (items.all { ids.add(it.contentId) }) ({ item: CatalogItem -> item.contentId }) else null
    }
    Shelf(app, title, items, key = key, posters = posters, action = action, itemKey = stableKey) { item, width ->
        if (posters) PosterCard(item, width) { app.watch(item) }
        else ArtCard(item.image, item.title, sessionLine(item), width, live = item.live, upcoming = item.upcoming) { app.watch(item) }
    }
    BrowseSectionGap()
}

/** A show's or documentary's portrait artwork, which carries its own title. */
@Composable
private fun PosterCard(item: CatalogItem, width: Dp, onClick: () -> Unit) {
    val artwork = rememberCardArtwork(item.image, width, 400, 600)
    Box(
        Modifier
            .width(width)
            .aspectRatio(2f / 3f)
            .pressable(onClick = onClick)
            .clip(controlShape(24.dp))
            .background(UiInk.surface)
    ) {
        AsyncImage(
            model = artwork,
            contentDescription = item.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** Request at least the displayed pixel width, up to the original CDN ceiling.
 * Bucket sizes so nearby viewport widths reuse the same encoded image. */
internal fun tvArtworkWidth(displayedPx: Int, maximumPx: Int): Int =
    ((displayedPx.coerceIn(1, maximumPx) + 63) / 64 * 64).coerceAtMost(maximumPx)

@Composable
private fun rememberCardArtwork(image: String?, displayedWidth: Dp, maxWidth: Int, maxHeight: Int): String? {
    val requestedWidth = if (rememberControlTv()) {
        val displayedPx = with(LocalDensity.current) { displayedWidth.roundToPx() }
        tvArtworkWidth(displayedPx, maxWidth)
    } else maxWidth
    val requestedHeight = (requestedWidth * maxHeight + maxWidth - 1) / maxWidth
    return remember(image, requestedWidth, requestedHeight) {
        F1TvApi.picture(image, requestedWidth, requestedHeight)
    }
}

/** Every season as a row of years; each opens the calendar on that season. */
@Composable
private fun SeasonsShelf(app: AppState) {
    Column {
        Text("Every season", style = UiType.title2, modifier = Modifier.padding(horizontal = SidePadding))
        Text(
            "Full races back to ${app.archiveSeasons.last()}",
            style = UiType.subhead,
            modifier = Modifier.padding(start = SidePadding, end = SidePadding, top = 2.dp, bottom = 4.dp),
        )
        LazyRow(
            state = app.rowState("seasons"),
            contentPadding = PaddingValues(horizontal = SidePadding),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            items(app.archiveSeasons) { year ->
                Text(
                    "$year",
                    style = UiType.title1,
                    modifier = Modifier
                        .pressable {
                            app.chooseCalendarSeason(year)
                            app.open(Screen.Calendar)
                        }
                        .padding(vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun HomeArtwork(pick: Pick, modifier: Modifier) {
    val image = pickImage(pick)
    val context = LocalContext.current
    val reducedMotion = LocalReduceMotion.current
    AsyncImage(
        model = remember(context, image, reducedMotion) {
            ImageRequest.Builder(context)
                .data(F1TvApi.picture(image, 1920, 1080))
                .memoryCachePolicy(CachePolicy.DISABLED)
                .placeholderMemoryCacheKey(F1TvApi.picture(image, 640, 360))
                .crossfade(if (reducedMotion) 0 else Motion.BROWSE_FADE_MS).build()
        },
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.background(UiInk.surfaceHigh),
    )
}

/** One slide's words and buttons: why it's here, what it is, and how to watch it. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PickHero(app: AppState, pick: Pick) {
    val config = LocalConfiguration.current
    val compactPortrait = BrowseLayoutPolicy.compactPortrait(
        config.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT,
        config.screenWidthDp.toFloat(),
    )
    val item = pick.item
    val resume = pick.resume
    val weekend = pick.weekend
    val now = System.currentTimeMillis()
    val nextSession = weekend?.let(app::nextSession)?.takeIf { it.startMs > now }
    if (item?.live == true) LiveMark(Modifier.padding(bottom = 6.dp))
    else Text(if (weekend != null && nextSession != null && weekend.isCurrent(now)) roundLabel(weekend) else pick.reason,
        style = UiType.footnote.copy(color = UiInk.primary.copy(alpha = 0.8f)))
    val title = when {
        item != null -> item.title
        resume != null -> resume.title.substringBefore(" · ")
        else -> weekend?.name.orEmpty()
    }
    val line = when {
        item != null -> listOfNotNull(
            item.meeting.takeIf { it.isNotEmpty() && !title.contains(it.substringBefore(" Grand Prix")) },
            item.subtitle.takeIf { it != "Live" },
            duration(item.durationSec),
        ).joinToString(" · ")
        resume != null -> {
            val left = (resume.durationMs - resume.positionMs).coerceAtLeast(0) / 1000
            listOfNotNull(
                resume.title.substringAfter(" · ", "").ifEmpty { null },
                if (left >= 3600) "${left / 3600}h ${left / 60 % 60}m left" else "${left / 60}m left",
            ).joinToString(" · ")
        }
        else -> weekend?.place.orEmpty()
    }
    Text(title, style = UiType.largeTitle.copy(
        fontFamily = LocalAppStyle.current.displayFace ?: FontFamily.Serif, fontWeight = FontWeight.Medium,
        fontSize = if (compactPortrait) 32.sp else 38.sp,
        lineHeight = if (compactPortrait) 36.sp else 43.sp),
        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp).matrixGlyph())
    if (line.isNotEmpty()) Text(line, style = UiType.subhead, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (weekend != null) {
        if (nextSession != null) RaceDayCountdown(nextSession.startMs, "${nextSession.title} starts in")
        else if (weekend.startMs > now) RaceDayCountdown(weekend.startMs, "Weekend starts in")
    }
    if (resume != null && !resume.live && resume.durationMs > 0) {
        Box(Modifier.padding(top = 10.dp).widthIn(max = 255.dp).fillMaxWidth()
            .height(3.dp).clip(CircleShape).background(UiInk.outline)) {
            Box(Modifier.fillMaxWidth((resume.positionMs.toFloat() / resume.durationMs).coerceIn(0f, 1f))
                .fillMaxHeight().background(UiInk.selection))
        }
    }
    Spacer(Modifier.height(if (compactPortrait) 12.dp else 16.dp))
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when {
            resume != null -> PrimaryButton("Resume", Icons.Rounded.PlayArrow) { app.resumeWatching(resume) }
            item != null -> {
                PrimaryButton(if (item.live) "Watch live" else "Play", Icons.Rounded.PlayArrow) { app.watch(item) }
                app.weekendOf(item)?.let { w -> SecondaryButton("Weekend") { app.open(Screen.Weekend(w)) } }
            }
            weekend != null -> {
                val ahead = weekend.startMs > System.currentTimeMillis() || app.nextSession(weekend) != null
                PrimaryButton(if (weekend.startMs > System.currentTimeMillis()) "Schedule" else "Sessions") {
                    app.open(Screen.Weekend(weekend))
                }
                // Sessions still to come: a way to be reminded of them.
                if (ahead) SecondaryButton(if (app.remindersOn) "Reminders on" else "Notify me") { app.openReminders() }
            }
        }
    }
}

/** Uses the catalog's start time and wakes only when the displayed minute changes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RaceDayCountdown(startsAtMs: Long, label: String) {
    val initialMinutes = (startsAtMs - System.currentTimeMillis() + 59_999L).coerceAtLeast(0L) / 60_000L
    val minutes by produceState(initialMinutes, key1 = startsAtMs) {
        while (true) {
            val remaining = (startsAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            value = (remaining + 59_999L) / 60_000L
            if (remaining == 0L) break
            delay((remaining - 1L) % 60_000L + 1L)
        }
    }
    if (minutes <= 0L) return
    Text(label, style = UiType.footnote, modifier = Modifier.padding(top = 12.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        val parts = listOf(minutes / 1_440L to "Days", minutes / 60L % 24L to "Hours", minutes % 60L to "Minutes")
        for ((value, unit) in parts) {
            Column {
                Text(value.toString().padStart(2, '0'), style = UiType.title1.copy(fontFeatureSettings = "tnum"))
                Text(unit, style = UiType.caption)
            }
        }
    }
}

/** Which slide is showing: small dots, the current one white. */
@Composable
private fun PageDots(count: Int, pager: PagerState, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(count) { i ->
            val on = pager.currentPage.mod(count) == i
            Box(Modifier.width(if (on) 24.dp else 8.dp).height(8.dp)
                .clip(CircleShape)
                .background(if (on) UiInk.accent else UiInk.tertiary.copy(alpha = 0.65f)))
        }
    }
}

@Composable
fun WeekendScreen(app: AppState, weekend: WeekendInfo, artKey: String?) {
    val dayFormat = rememberWeekendDates()
    val content = app.weekendContent[weekend.meetingKey]
    val fadeDurationMs = if (LocalReduceMotion.current) 0 else Motion.BROWSE_FADE_MS
    ArtPage(
        image = weekend.image,
        artKey = artKey,
        title = weekend.name,
        listState = rememberLazyListState(),
        leading = { backdrop -> GlyphButton(Icons.Rounded.ArrowBackIosNew, "Back", backdrop = backdrop) { app.back() } },
        hero = {
            Text("${roundLabel(weekend)} · ${dayFormat.dates(weekend)}", style = UiType.footnote.copy(color = UiInk.primary.copy(alpha = 0.8f)))
            Text(weekend.name, style = UiType.largeTitle, modifier = Modifier.padding(top = 2.dp))
            Text(weekend.place, style = UiType.subhead)
        },
    ) {
        item { Spacer(Modifier.height(20.dp)) }
        item {
            AnimatedVisibility(content == null,
                enter = fadeIn(tween(fadeDurationMs)),
                exit = fadeOut(tween(fadeDurationMs))) {
                Text("Loading sessions…", style = UiType.subhead, modifier = Modifier.padding(horizontal = SidePadding))
            }
        }
        if (content != null) {
            if (content.sessions.isEmpty() && content.videos.isEmpty()) {
                item {
                    Text(
                        "Sessions show up here once they start.",
                        style = UiType.subhead,
                        modifier = Modifier.padding(horizontal = SidePadding),
                    )
                }
            }
            if (content.schedule.isNotEmpty()) {
                // F1 TV's own layout: the schedule by day, then its rows in its order
                // (live and replays, press conferences, past races here).
                item {
                    WeekendSchedule(app, weekend, dayFormat, content.schedule, content.sessions, "Schedule")
                    BrowseSectionGap()
                }
                content.rows.forEachIndexed { index, row ->
                    item(
                        key = "weekend-${weekend.meetingKey}-shelf-${row.title}-$index",
                        contentType = "video-shelf",
                    ) {
                        VideoShelf(app, rowTitle(row.title), row.items,
                            key = "w${weekend.meetingKey}-shelf-$index")
                    }
                }
            } else {
                val sessionsShelf: @Composable () -> Unit = {
                    Shelf(app, "Sessions", content.sessions, key = "w${weekend.meetingKey}-sessions") { item, width ->
                        ArtCard(item.image, item.title, sessionLine(item), width, live = item.live, upcoming = item.upcoming) {
                            app.watch(item)
                        }
                    }
                }
                val videosShelf: @Composable () -> Unit = {
                    Shelf(app, "Highlights and shows", content.videos, key = "w${weekend.meetingKey}-shows") { item, width ->
                        ArtCard(item.image, item.title, sessionLine(item), width, live = item.live, upcoming = item.upcoming) {
                            app.watch(item)
                        }
                    }
                }
                // Before the first session can be watched, the warm-up show and press conferences
                // are all there is to play, so they lead, as F1 TV's "Live & Replays" row does.
                val videosFirst = content.sessions.all { it.upcoming } && content.videos.any { !it.upcoming }
                item {
                    if (videosFirst) videosShelf() else sessionsShelf()
                    BrowseSectionGap()
                }
                item { if (videosFirst) sessionsShelf() else videosShelf() }
            }
        }
    }
}

/** A show's or documentary's page: its episodes, a row per season. */
@Composable
fun CollectionScreen(app: AppState, pageId: Int, title: String) {
    val page = app.collections[pageId]
    ArtPage(
        image = page?.image,
        artKey = null,
        title = title,
        listState = rememberLazyListState(),
        leading = { backdrop -> GlyphButton(Icons.Rounded.ArrowBackIosNew, "Back", backdrop = backdrop) { app.back() } },
        hero = {
            Text(page?.title?.ifBlank { null } ?: title, style = UiType.largeTitle)
            page?.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = UiType.subhead, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
        },
    ) {
        item { Spacer(Modifier.height(20.dp)) }
        if (page == null) item { Text("Loading…", style = UiType.subhead, modifier = Modifier.padding(horizontal = SidePadding)) }
        page?.rows?.forEachIndexed { index, row ->
            item(key = "collection-$pageId-shelf-${row.title}-$index", contentType = "video-shelf") {
                VideoShelf(app, row.title, row.items, key = "c$pageId-shelf-$index")
            }
        }
    }
}

/** The races F1 TV viewers watch most, a row per season, and the way to every season. */
@Composable
fun ArchiveScreen(app: AppState) {
    val races = app.archive
    ArtPage(
        image = races?.firstOrNull()?.image,
        artKey = null,
        title = "From the archive",
        listState = rememberLazyListState(),
        leading = { backdrop -> GlyphButton(Icons.Rounded.ArrowBackIosNew, "Back", backdrop = backdrop) { app.back() } },
        hero = {
            Text("From the archive", style = UiType.largeTitle)
            Text("The races F1 TV viewers watch most. Every season since ${app.archiveSeasons.last()} is in the calendar.", style = UiType.subhead)
            Spacer(Modifier.height(16.dp))
            SecondaryButton("Every season") { app.open(Screen.Calendar) }
        },
    ) {
        item { Spacer(Modifier.height(20.dp)) }
        if (races == null) item { Text("Loading…", style = UiType.subhead, modifier = Modifier.padding(horizontal = SidePadding)) }
        races.orEmpty().groupBy { it.year }.toSortedMap(compareByDescending { it }).forEach { (year, list) ->
            item(key = "archive-shelf-$year", contentType = "video-shelf") {
                VideoShelf(app, if (year > 0) "$year" else "More races", list, key = "archive-$year")
            }
        }
    }
}
