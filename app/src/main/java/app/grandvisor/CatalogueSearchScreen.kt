package app.grandvisor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

@Composable
internal fun CatalogueSearchScreen(app: AppState) {
    val epoch = app.catalogueEpoch
    val queryText = app.submittedCatalogueQuery
    val query = remember(epoch, queryText) { CatalogueSearch(queryText) }
    val years = if (query.years.isEmpty()) app.archiveSeasons else app.archiveSeasons.filter { it in query.years }
    var loading by remember(epoch, queryText) { mutableStateOf(!query.empty) }
    var retry by remember(epoch, queryText) { mutableIntStateOf(0) }
    val firstAction = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val list = rememberLazyListState()

    LaunchedEffect(Unit) { if (app.isTv) firstAction.requestFocus() }
    LaunchedEffect(epoch, queryText, years, retry) {
        if (query.empty) return@LaunchedEffect
        loading = true
        // Newest seasons show up first. Keep catalogue requests bounded and reuse the
        // account-scoped Calendar cache and its in-flight requests.
        loadSearchYears(years) { year ->
            if (app.catalogueEpoch == epoch && app.submittedCatalogueQuery == queryText)
                app.loadCatalogueSeason(year)?.join()
        }
        loading = false
    }

    var matches by remember(epoch, queryText) { mutableStateOf(emptyList<SearchResult>()) }
    LaunchedEffect(epoch, queryText, years) {
        if (query.empty) return@LaunchedEffect
        val perYear = mutableMapOf<Int, Pair<List<*>, List<SearchResult>>>()
        snapshotFlow {
            val weekends = years.filter { it >= AppState.FIRST_WEEKEND_SEASON }.map { year ->
                year to if (year == app.season && app.weekends.isNotEmpty()) app.weekends.toList()
                    else app.pastWeekends[year].orEmpty()
            }
            val classic = years.filter { it < AppState.FIRST_WEEKEND_SEASON }
                .map { year -> year to app.classicVideos[year].orEmpty() }
            weekends to classic
        }.collectLatest { (weekends, classic) ->
            matches = withContext(Dispatchers.Default) {
                val owner = currentCoroutineContext()
                fun results(year: Int, source: List<*>, match: () -> List<SearchResult>): List<SearchResult> {
                    val cached = perYear[year]
                    if (cached != null && cached.first == source) return cached.second
                    return match().also { perYear[year] = source to it }
                }
                buildList {
                    for ((year, events) in weekends) addAll(results(year, events) {
                        events.asReversed().mapNotNull { event ->
                            owner.ensureActive()
                            if (!query.matches(year,event)) null else SearchResult("$year:${event.meetingKey}",event.name,
                                listOf(year.toString(),event.place).filter(String::isNotBlank).joinToString(" · "),
                                Screen.Weekend(event),null)
                        }
                    })
                    for ((year, videos) in classic) addAll(results(year, videos) {
                        videos.mapNotNull { video ->
                            owner.ensureActive()
                            if (!query.matches(video)) null else SearchResult("video:${video.contentId}",video.title,
                                listOfNotNull(year.toString(),video.subtitle).joinToString(" · "),null,video)
                        }
                    })
                }.distinctBy { it.key }
            }
        }
    }
    val missing = !query.empty && !loading && years.any { !app.catalogueSeasonAvailable(it) }
    fun submit() {
        keyboard?.hide()
        val next = app.catalogueQuery.trim()
        if (next != queryText) app.submittedCatalogueQuery = next else if (missing) retry++
    }

    Box(Modifier.fillMaxSize().background(UiInk.background), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 900.dp).fillMaxWidth().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlyphButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back") { app.back() }
                Text("Search", style = UiType.title2)
            }
            OutlinedTextField(
                value = app.catalogueQuery,
                onValueChange = { app.catalogueQuery = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).tvFocusRing()
                    .focusRequester(firstAction)
                    .onPreviewKeyEvent { event ->
                        if (app.isTv && event.key == Key.DirectionCenter && event.type == KeyEventType.KeyUp) {
                            keyboard?.show()
                            true
                        } else false
                    },
                label = { Text("Race, circuit, location or season") },
                placeholder = { Text("Silverstone ${app.season - 1}") },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, showKeyboardOnFocus = !app.isTv),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
            )
            PrimaryButton("Search", Icons.Rounded.Search,
                modifier = Modifier.align(Alignment.End).padding(horizontal = 16.dp, vertical = 8.dp),
                enabled = app.catalogueQuery.isNotBlank(), onClick = ::submit)
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (query.empty || loading || matches.isEmpty()) item(key = "status") {
                    Text(when {
                        query.empty -> "Try British ${app.season - 3}, ${app.season - 1}, or Dutch ${app.season}."
                        loading -> "Searching seasons…"
                        missing -> "Some seasons could not be loaded."
                        else -> "No results for “$queryText”."
                    }, style = UiType.subhead, modifier = Modifier.padding(vertical = 10.dp))
                }
                items(matches, key = { it.key }) { result ->
                    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).pressable {
                        keyboard?.hide()
                        result.screen?.let(app::open) ?: result.video?.let { app.watch(it) }
                    }.clip(RoundedCornerShape(16.dp)).background(UiInk.surface).padding(12.dp)) {
                        Text(result.title, style = UiType.headline)
                        Text(result.subtitle, style = UiType.caption)
                    }
                }
                if (missing) item(key = "retry") {
                    Column(Modifier.padding(vertical = 10.dp)) {
                        if (matches.isNotEmpty()) Text("Some seasons could not be loaded.", style = UiType.subhead)
                        SecondaryButton("Retry missing seasons") { retry++ }
                    }
                }
            }
        }
    }
}

private data class SearchResult(val key: String, val title: String, val subtitle: String,
    val screen: Screen.Weekend?, val video: CatalogItem?)
