package org.logdroid.app

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.PagingData
import androidx.paging.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private val viewer by lazy { ViewModelProvider(this)[ViewerModel::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receive(intent)
        val settings = getSharedPreferences("appearance", MODE_PRIVATE)
        @Suppress("DEPRECATION")
        val installed = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        viewer.beginUpdateCheck(installed)
        setContent {
            var dark by remember { mutableStateOf(settings.getBoolean("dark", true)) }
            val update by viewer.stableUpdate.collectAsStateWithLifecycle()
            var dismissedTag by rememberSaveable { mutableStateOf<String?>(null) }
            SideEffect {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = Color(0xFFBBCAFF)) else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Viewer(viewer, dark) {
                        dark = !dark
                        settings.edit().putBoolean("dark", dark).apply()
                    }
                }
                update?.takeIf { it.tag != dismissedTag }?.let { release ->
                    AlertDialog(
                        onDismissRequest = { dismissedTag = release.tag },
                        title = { Text(stringResource(R.string.update_title)) },
                        text = { Text(stringResource(R.string.update_message, release.tag)) },
                        confirmButton = {
                            TextButton(onClick = {
                                dismissedTag = release.tag
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url)))
                                } catch (_: android.content.ActivityNotFoundException) {
                                    // No browser is available on this device.
                                }
                            }) { Text(stringResource(R.string.update_open)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { dismissedTag = release.tag }) {
                                Text(stringResource(R.string.close))
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    @Suppress("DEPRECATION")
    private fun receive(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        uri?.let(viewer::open)
    }
}

private val severityColors = mapOf(
    "TRACE" to Color(0xFF9BA8BA), "DEBUG" to Color(0xFF80BFFF),
    "INFO" to Color(0xFF7BD9AA), "WARN" to Color(0xFFFFCF5A),
    "ERROR" to Color(0xFFFF747D), "FATAL" to Color(0xFFD8A3FF)
)
private val lightSeverityColors = mapOf(
    "TRACE" to Color(0xFF49566A), "DEBUG" to Color(0xFF12598B),
    "INFO" to Color(0xFF186343), "WARN" to Color(0xFF795300),
    "ERROR" to Color(0xFF9B2433), "FATAL" to Color(0xFF73399F)
)

@Composable
private fun levelColors() =
    if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) lightSeverityColors else severityColors

private data class PresentedEvent(val page: EventPages, val event: Event)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Viewer(model: ViewerModel, dark: Boolean, toggleTheme: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val pages = model.pages.collectAsStateWithLifecycle().value
    val session = state.session
    val presentation = remember(pages, session) {
        if (pages.session == session) pages.rows.map { batch -> batch.map { PresentedEvent(pages, it) } }
        else flowOf(PagingData.empty())
    }
    val entries = presentation.collectAsLazyPagingItems()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::open) }
    val snapshot = entries.itemSnapshotList
    val presentedPage = snapshot.items.firstOrNull()?.page
    val initialAnchor = presentedPage?.anchor?.takeIf { it.position in snapshot.indices }
    val listState = key(session, presentedPage) {
        rememberLazyListState(initialAnchor?.position ?: 0, initialAnchor?.offset ?: 0)
    }
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(model.query) }
    var searchOpen by rememberSaveable { mutableStateOf(model.query.isNotEmpty()) }
    val searchFocus = remember { FocusRequester() }
    var filters by remember { mutableStateOf(model.filters) }
    LaunchedEffect(state.searching, state.error) {
        if (!state.searching) filters = model.filters
    }
    var showFilters by remember { mutableStateOf(false) }
    var showArchive by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var selected by remember(state.session, pages.session) { mutableStateOf(emptyMap<Long, Event>()) }
    var copying by remember(state.session, pages.session) { mutableStateOf(false) }
    val pageCount = if (pages.session == session) snapshot.size else 0
    val currentPageCount = if (presentedPage === pages) pageCount else 0

    fun scrollAnchor(): ViewportAnchor? {
        val page = presentedPage ?: return null
        val first = listState.firstVisibleItemIndex
        if (first !in 0 until pageCount) return null
        val row = snapshot[first]?.event
        return ViewportAnchor(page.generation, first, row?.id, if (row == null) 0 else listState.firstVisibleItemScrollOffset)
    }

    fun toggleSelection(event: Event) {
        selected = if (event.id in selected) selected - event.id else selected + (event.id to event)
    }

    fun copySelection() {
        val session = state.session
        val events = selected.values.toList()
        copying = true
        scope.launch {
            try {
                val text = model.copyText(events, session)
                if (model.pages.value.session != session) return@launch
                if (text == null) {
                    snackbar.showSnackbar(context.getString(R.string.copy_too_large))
                    return@launch
                }
                val clip = ClipData.newPlainText(context.getString(R.string.log_file), text)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                if (Build.VERSION.SDK_INT < 33) snackbar.showSnackbar(context.getString(R.string.copied))
            } catch (_: java.io.IOException) {
                if (model.pages.value.session == session) snackbar.showSnackbar(context.getString(R.string.copy_failed))
            } finally {
                copying = false
            }
        }
    }

    fun closeSearch() {
        searchOpen = false
        query = ""
        model.updateQuery(query, filters)
    }

    BackHandler(enabled = searchOpen || selected.isNotEmpty()) {
        if (selected.isNotEmpty()) selected = emptyMap() else closeSearch()
    }

    fun move(forward: Boolean) {
        if (currentPageCount == 0) return
        scope.launch {
            val hit = model.move(forward) ?: return@launch
            val position = hit.row.position
            val ready = withTimeoutOrNull(1500) {
                snapshotFlow { entries.itemCount > position && entries.itemSnapshotList.items.firstOrNull()?.page === pages }
                    .first { it }
            }
            val current = model.state.value
            if (ready != null && pages === model.pages.value && hit.revision == current.revision && hit.session == current.session) {
                listState.scrollToItem(position)
                model.navigatedTo(hit)
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = toggleTheme) {
                        Icon(
                            painterResource(if (dark) R.drawable.ic_day else R.drawable.ic_night),
                            contentDescription = stringResource(if (dark) R.string.light_theme else R.string.dark_theme)
                        )
                    }
                },
                title = { Text(state.name?.ifEmpty { "LogDroid" } ?: stringResource(R.string.log_file), maxLines = 1) },
                actions = { TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.open)) } }
            )
            if (state.entries.size > 1) {
                TextButton(onClick = { showArchive = true }) { Text(state.entry ?: stringResource(R.string.choose_log)) }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showFilters = true }) {
                    Text(if (filters.count == 0) stringResource(R.string.filters)
                        else stringResource(R.string.filters_count, filters.count))
                }
                Text(pluralStringResource(R.plurals.entry_count, pageCount, pageCount), Modifier.weight(1f))
                IconButton(enabled = currentPageCount > 0, onClick = {
                    scope.launch {
                        if (model.pages.value === pages && entries.itemSnapshotList.items.firstOrNull()?.page === pages) {
                            listState.scrollToItem(entries.itemCount - 1)
                        }
                    }
                }) {
                    Icon(painterResource(R.drawable.ic_bottom), contentDescription = stringResource(R.string.scroll_bottom))
                }
                if (searchOpen) {
                    TextButton(onClick = ::closeSearch) { Text(stringResource(R.string.close)) }
                } else {
                    IconButton(onClick = { searchOpen = true }) {
                        Icon(painterResource(R.drawable.ic_search), contentDescription = stringResource(R.string.search))
                    }
                }
            }
            if (searchOpen) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it.take(4096); model.updateQuery(query, filters) },
                        label = { Text(stringResource(R.string.search)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f).focusRequester(searchFocus)
                    )
                    TextButton(enabled = state.matches > 0L && currentPageCount > 0, onClick = { move(false) }) { Text("↑") }
                    TextButton(enabled = state.matches > 0L && currentPageCount > 0, onClick = { move(true) }) { Text("↓") }
                }
                if (query.isNotEmpty()) {
                    // Above Int.MAX_VALUE only the final two digits affect Russian plurals.
                    val quantity = if (state.matches <= Int.MAX_VALUE) state.matches.toInt()
                        else (100 + state.matches % 100).toInt()
                    Text(pluralStringResource(R.plurals.match_count, quantity, state.matches),
                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                }
                LaunchedEffect(Unit) { searchFocus.requestFocus() }
            }
            if (state.busy || state.searching) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.busy) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.read_progress, state.bytes / 1024), Modifier.weight(1f))
                    TextButton(onClick = model::cancel) { Text(stringResource(R.string.cancel)) }
                }
            }
            state.error?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
            }
            if (selected.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { selected = emptyMap() }) {
                        Text(stringResource(R.string.selected_count, selected.size))
                    }
                    TextButton(enabled = !copying, onClick = ::copySelection) { Text(stringResource(R.string.copy)) }
                    TextButton(enabled = selected.values.any { it.logger.isNotEmpty() }, onClick = {
                        val names = selected.values.map { it.logger }.filter { it.isNotEmpty() }.toSet()
                        filters = filters.copy(included = filters.included - names, excluded = filters.excluded + names)
                        selected = emptyMap()
                        model.updateQuery(query, filters, scrollAnchor())
                    }) { Text(stringResource(R.string.exclude_loggers)) }
                }
            }
            Box(Modifier.weight(1f)) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(pageCount, key = { index ->
                        snapshot.getOrNull(index)?.event?.id?.let { "$session:$it" } ?: "placeholder:$index"
                    }) { index ->
                        if (entries.itemSnapshotList === snapshot && index in snapshot.indices) entries[index]
                        val row = snapshot.getOrNull(index)?.takeIf { it.page.session == session }
                        if (row == null) {
                            Spacer(Modifier.height(64.dp))
                        } else {
                            val event = row.event
                            val hit = state.hit?.takeIf { it.session == row.page.session && it.row.eventId == event.id }
                            EventRow(model, event, query, row.page.session, hit, event.id in selected,
                                toggleSelection = { toggleSelection(event) },
                                selectOnClick = selected.isNotEmpty())
                            HorizontalDivider()
                        }
                    }
                }
                FastScrollIndicator(listState, currentPageCount, pages,
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(36.dp))
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }
    if (showArchive && state.entries.size > 1) {
        AlertDialog(
            onDismissRequest = { showArchive = false },
            title = { Text(stringResource(R.string.archive_logs)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    items(state.entries) { name ->
                        Text(name, Modifier.fillMaxWidth().clickable {
                            showArchive = false
                            model.openEntry(name)
                        }.padding(vertical = 12.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showArchive = false }) { Text(stringResource(R.string.close)) } }
        )
    }
    if (showFilters) {
        FilterSheet(model, filters, dismiss = { showFilters = false }) {
            filters = it
            model.updateQuery(query, it, scrollAnchor())
            showFilters = false
        }
    }
}

@Composable
private fun FastScrollIndicator(list: LazyListState, total: Int, pages: EventPages, modifier: Modifier) {
    var visible by remember(list) { mutableStateOf(false) }
    var dragging by remember(list, pages) { mutableStateOf(false) }
    var dragFraction by remember(list, pages) { mutableFloatStateOf(0f) }
    val currentTotal by rememberUpdatedState(total)
    LaunchedEffect(list, pages) {
        snapshotFlow { list.isScrollInProgress || dragging }.collectLatest { active ->
            if (active) visible = true
            else {
                delay(2000)
                visible = false
            }
        }
    }
    val rows = list.layoutInfo.visibleItemsInfo.size
    val visibleRows by rememberUpdatedState(rows)
    if ((visible || dragging) && total > rows && rows > 0) {
        BoxWithConstraints(modifier.padding(end = 3.dp)) {
            val handle = minOf(44.dp, maxHeight)
            val travel = maxHeight - handle
            val travelPx = with(LocalDensity.current) { travel.toPx() }.coerceAtLeast(1f)
            val fraction = (list.firstVisibleItemIndex.toFloat() / (total - rows)).coerceIn(0f, 1f)
            val currentFraction by rememberUpdatedState(fraction)
            Box(Modifier.align(Alignment.TopEnd).fillMaxHeight().width(3.dp)
                .background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
            Box(Modifier.align(Alignment.TopEnd)
                .offset(y = travel * if (dragging) dragFraction else fraction)
                .size(width = 32.dp, height = handle)
                .pointerInput(list, pages, travelPx) {
                    detectVerticalDragGestures(
                        onDragStart = { dragFraction = currentFraction; dragging = true },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false }
                    ) { change, amount ->
                        change.consume()
                        dragFraction = (dragFraction + amount / travelPx).coerceIn(0f, 1f)
                        if (currentTotal > 0) {
                            val target = if (dragFraction == 1f) currentTotal - 1
                            else (dragFraction * (currentTotal - visibleRows).coerceAtLeast(0)).roundToInt()
                            list.requestScrollToItem(target)
                        }
                    }
                }, contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.width(10.dp).fillMaxHeight()
                    .background(MaterialTheme.colorScheme.primary, CircleShape))
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun EventRow(
    model: ViewerModel, event: Event, query: String, session: String, hit: SearchHit?,
    selected: Boolean, toggleSelection: () -> Unit, selectOnClick: Boolean
) {
    var expanded by remember(event) { mutableStateOf(false) }
    val message by produceState(TextWindow(""), event, expanded, session, if (expanded) null else hit, query) {
        value = model.text(event, expanded, session, hit.takeUnless { expanded }, query)
    }
    val expandedHit by produceState(TextWindow(""), event, expanded, session, hit, query) {
        value = if (expanded && hit != null) model.text(event, true, session, hit, query) else TextWindow("")
    }
    val messageText = remember(message, query) { highlightMarkup(message, query) }
    val color = levelColors()[event.level] ?: MaterialTheme.colorScheme.outline
    val hasHeader = event.time.isNotEmpty()
    Column(Modifier.fillMaxWidth()
        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
        .combinedClickable(onLongClick = toggleSelection,
            onClick = { if (selectOnClick) toggleSelection() else expanded = !expanded })
        .padding(12.dp)) {
        if (hasHeader) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).background(color, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(highlight(event.time, query), style = MaterialTheme.typography.labelMedium)
                if (expanded) Text("  ${event.level}", color = color)
                else if (event.logger.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    CompactLogger(event.logger.substringAfterLast('.'), query, Modifier.weight(1f))
                }
            }
            if (expanded) Text(highlight(event.logger, query), style = MaterialTheme.typography.labelMedium)
        }
        if (expandedHit.active != null) {
            val contextText = remember(expandedHit, query) { highlightMarkup(expandedHit, query) }
            Text(contextText, fontFamily = FontFamily.Monospace)
            HorizontalDivider()
        }
        Text(messageText, fontFamily = FontFamily.Monospace,
            maxLines = if (expanded || hit != null) Int.MAX_VALUE else 3)
        if (message.truncated && expanded) {
            Text(stringResource(R.string.truncated_entry), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun CompactLogger(name: String, query: String, modifier: Modifier) {
    val style = MaterialTheme.typography.labelMedium
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val width = with(LocalDensity.current) { maxWidth.roundToPx() }
        val label = remember(name, width, style, measurer) {
            fun fits(value: String) = !measurer.measure(value, style, softWrap = false, maxLines = 1,
                constraints = Constraints(maxWidth = width)).didOverflowWidth
            if (fits(name)) name
            else {
                // Search by Unicode code point so a suffix cannot start inside a surrogate pair.
                var low = 0
                var high = name.codePointCount(0, name.length)
                fun suffix(count: Int) = "…" + name.substring(name.offsetByCodePoints(name.length, -count))
                while (low < high) {
                    val middle = (low + high + 1) / 2
                    if (fits(suffix(middle))) low = middle else high = middle - 1
                }
                suffix(low)
            }
        }
        Text(highlight(label, query), style = style, maxLines = 1, overflow = TextOverflow.Clip, softWrap = false)
    }
}

private fun highlightMarkup(window: TextWindow, query: String): androidx.compose.ui.text.AnnotatedString {
    val rendered = renderLogMarkup(window.text)
    val active = window.active?.let(rendered::map)
    if (window.active != null && active == null) return highlight(window.text, query, window.active)
    return highlight(rendered.text, query, active, rendered.styles)
}

private fun LogStyle.span(): SpanStyle = when (name) {
    "b" -> SpanStyle(fontWeight = FontWeight.Bold)
    "strong" -> SpanStyle(fontWeight = FontWeight.ExtraBold)
    "i", "em" -> SpanStyle(fontStyle = FontStyle.Italic)
    "sub" -> SpanStyle(baselineShift = BaselineShift.Subscript)
    "sup" -> SpanStyle(baselineShift = BaselineShift.Superscript)
    "del" -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    "ins" -> SpanStyle(textDecoration = TextDecoration.Underline)
    "mark" -> SpanStyle(background = Color.Yellow, color = Color.Black)
    "big" -> SpanStyle(fontSize = 1.15.em)
    "small" -> SpanStyle(fontSize = 0.85.em)
    "extrabig" -> SpanStyle(fontSize = 1.3.em)
    "extrasmall" -> SpanStyle(fontSize = 0.7.em)
    "font" -> {
        val color = fontAttribute("color")?.let {
            val value = if (it.startsWith('#') && it.length == 4) {
                "#" + it.drop(1).map { digit -> "$digit$digit" }.joinToString("")
            } else it
            runCatching { Color(android.graphics.Color.parseColor(value)) }.getOrNull()
        } ?: Color.Unspecified
        val family = when (fontAttribute("face")?.lowercase()) {
            "monospace", "consolas", "courier new" -> FontFamily.Monospace
            "serif", "times new roman" -> FontFamily.Serif
            "sans-serif", "arial", "segoe ui" -> FontFamily.SansSerif
            else -> null
        }
        SpanStyle(color = color, fontFamily = family)
    }
    else -> SpanStyle()
}

private fun highlight(text: String, query: String, active: IntRange? = null, styles: List<LogStyle> = emptyList()) = buildAnnotatedString {
    append(text)
    styles.forEach { addStyle(it.span(), it.start, it.end) }
    if (query.isEmpty()) {
        return@buildAnnotatedString
    }
    var start = 0
    while (start < text.length) {
        val match = text.indexOf(query, start, ignoreCase = true)
        if (match < 0) break
        start = match + query.length
        addStyle(SpanStyle(background = Color(0xFF725210), color = Color.White), match, start)
    }
    if (active != null) {
        addStyle(SpanStyle(background = Color(0xFFFFCF5A), color = Color.Black), active.first, active.last + 1)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterSheet(model: ViewerModel, current: Filters, dismiss: () -> Unit, apply: (Filters) -> Unit) {
    var draft by remember { mutableStateOf(current) }
    var exclusionInput by remember { mutableStateOf("") }
    fun withPendingExclusion(): Filters {
        if (exclusionInput.isBlank()) return draft
        return draft.copy(messageExclusions = draft.messageExclusions + (exclusionInput to true))
    }

    var loggerSearch by remember { mutableStateOf("") }
    var showLevels by remember { mutableStateOf(false) }
    val loggers by produceState(emptyList()) { value = model.loggers() }
    val loggerNames = remember(loggers, draft.included, draft.excluded, loggerSearch) {
        (loggers + draft.included + draft.excluded).distinct().filter { it.contains(loggerSearch, true) }
            .sortedWith(compareBy<String> { it !in draft.included && it !in draft.excluded }.thenBy { it })
    }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().heightIn(max = 580.dp).padding(horizontal = 18.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { apply(Filters()) }) { Text(stringResource(R.string.reset)) }
                Button(onClick = { apply(withPendingExclusion()) }) { Text(stringResource(R.string.apply)) }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            item {
                OutlinedTextField(draft.contains, { draft = draft.copy(contains = it.take(4096)) },
                    label = { Text(stringResource(R.string.contains)) }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(exclusionInput, { exclusionInput = it.take(4096) },
                        label = { Text(stringResource(R.string.exclude)) },
                        singleLine = true, modifier = Modifier.weight(1f))
                    TextButton(enabled = exclusionInput.isNotBlank(), onClick = {
                        draft = withPendingExclusion()
                        exclusionInput = ""
                    }) { Text(stringResource(R.string.add_exclusion)) }
                }
            }
            items(draft.messageExclusions.keys.toList(), key = { "exclusion:$it" }) { text ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.messageExclusions[text] == true, onCheckedChange = { enabled ->
                        draft = draft.copy(messageExclusions = draft.messageExclusions + (text to enabled))
                    })
                    Text(text, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        draft = draft.copy(messageExclusions = draft.messageExclusions - text)
                    }) { Text(stringResource(R.string.remove_exclusion)) }
                }
            }
            item {
                val minimum = severityColors.keys.firstOrNull { it in draft.levels }
                Box {
                    OutlinedButton(onClick = { showLevels = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.log_levels, minimum ?: stringResource(R.string.filter_any),
                            draft.excludedLevels.size))
                    }
                    DropdownMenu(expanded = showLevels, onDismissRequest = { showLevels = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.filter_any)) }, onClick = {
                            draft = draft.copy(levels = emptySet())
                            showLevels = false
                        })
                        for ((level, color) in levelColors()) {
                            DropdownMenuItem(
                                modifier = if (level == minimum) Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
                                    else Modifier,
                                text = { Text(level, color = color) },
                                leadingIcon = {
                                    Checkbox(checked = level !in draft.excludedLevels, onCheckedChange = { enabled ->
                                        draft = draft.copy(excludedLevels = draft.excludedLevels.with(level, !enabled))
                                    })
                                },
                                onClick = {
                                    draft = draft.copy(levels = severityColors.keys.dropWhile { it != level }.toSet())
                                    showLevels = false
                                }
                            )
                        }
                    }
                }
            }
            item {
                OutlinedTextField(loggerSearch, { loggerSearch = it }, label = { Text(stringResource(R.string.logger_name)) },
                    modifier = Modifier.fillMaxWidth())
            }
            items(loggerNames, key = { "logger:$it" }) { name ->
                MatchControl(name, name in draft.included, name in draft.excluded) { mode ->
                    draft = draft.copy(
                        included = draft.included.with(name, mode == MatchMode.INCLUDE),
                        excluded = draft.excluded.with(name, mode == MatchMode.EXCLUDE)
                    )
                }
            }
            }
        }
    }
}

private enum class MatchMode(val label: Int) {
    ANY(R.string.filter_any), INCLUDE(R.string.include), EXCLUDE(R.string.exclude)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MatchControl(name: String, included: Boolean, excluded: Boolean, pick: (MatchMode) -> Unit) {
    val selected = when {
        excluded -> MatchMode.EXCLUDE
        included -> MatchMode.INCLUDE
        else -> MatchMode.ANY
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        val next = MatchMode.entries[(selected.ordinal + 1) % MatchMode.entries.size]
        FilterChip(selected = selected != MatchMode.ANY, onClick = { pick(next) },
            label = { Text(stringResource(selected.label)) })
        }
}

private fun Set<String>.with(value: String, present: Boolean) = if (present) this + value else this - value

