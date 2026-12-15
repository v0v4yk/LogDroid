package org.logdroid.app

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private val viewer by lazy { ViewModelProvider(this)[ViewerModel::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receive(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFBBCAFF))) {
                Surface(Modifier.fillMaxSize()) { Viewer(viewer) }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Viewer(model: ViewerModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val pages by model.pages.collectAsStateWithLifecycle()
    val entries = pages.rows.collectAsLazyPagingItems()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::open) }
    val listState = key(state.session) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(model.query) }
    var searchOpen by rememberSaveable { mutableStateOf(model.query.isNotEmpty()) }
    val searchFocus = remember { FocusRequester() }
    var filters by remember { mutableStateOf(model.filters) }
    var showFilters by remember { mutableStateOf(false) }
    var showArchive by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var selected by remember(state.session, pages.session) { mutableStateOf(emptyMap<Long, Event>()) }
    var copying by remember(state.session, pages.session) { mutableStateOf(false) }
    val pageCount = if (pages.session == state.session) entries.itemCount else 0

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
        scope.launch {
            val hit = model.move(forward) ?: return@launch
            val position = hit.row.position
            val ready = withTimeoutOrNull(1500) {
                snapshotFlow { entries.itemCount }.first { it > position }
            }
            val current = model.state.value
            if (ready != null && hit.revision == current.revision && hit.session == current.session) {
                listState.scrollToItem(position)
                model.navigatedTo(hit)
            }
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        TopAppBar(
            title = { Text(state.name?.ifEmpty { "LogDroid" } ?: stringResource(R.string.log_file), maxLines = 1) },
            actions = { TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.open)) } }
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (state.entries.isNotEmpty()) {
                TextButton(onClick = { showArchive = true }) { Text(state.entry ?: stringResource(R.string.choose_log)) }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showFilters = true }) {
                    Text(if (filters.count == 0) stringResource(R.string.filters)
                        else stringResource(R.string.filters_count, filters.count))
                }
                Text(pluralStringResource(R.plurals.entry_count, state.count, state.count), Modifier.weight(1f))
                IconButton(enabled = pageCount > 0, onClick = {
                    scope.launch {
                        if (model.pages.value === pages && entries.itemCount > 0) {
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
                    TextButton(enabled = state.matches > 0L, onClick = { move(false) }) { Text("↑") }
                    TextButton(enabled = state.matches > 0L, onClick = { move(true) }) { Text("↓") }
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
                        model.updateQuery(query, filters)
                    }) { Text(stringResource(R.string.exclude_loggers)) }
                }
            }
            Box(Modifier.weight(1f)) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(pageCount, key = entries.itemKey { "${state.session}:${it.id}" }) { index ->
                        val event = entries[index]
                        if (event == null) {
                            Spacer(Modifier.height(64.dp))
                        } else {
                            val hit = state.hit?.takeIf { it.row.eventId == event.id }
                            EventRow(model, event, query, pages.session, hit, event.id in selected,
                                toggleSelection = { toggleSelection(event) },
                                selectOnClick = selected.isNotEmpty())
                            HorizontalDivider()
                        }
                    }
                }
                FastScrollIndicator(listState, pageCount, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(5.dp))
            }
        }
    }
    if (showArchive) {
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
            model.updateQuery(query, it)
            showFilters = false
        }
    }
}

@Composable
private fun FastScrollIndicator(list: LazyListState, total: Int, modifier: Modifier) {
    var visible by remember(list) { mutableStateOf(false) }
    LaunchedEffect(list) {
        var index = list.firstVisibleItemIndex
        var offset = list.firstVisibleItemScrollOffset
        var time = SystemClock.uptimeMillis()
        var lastFast = time - 1000
        snapshotFlow {
            Triple(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, list.isScrollInProgress)
        }.collectLatest { (nextIndex, nextOffset, scrolling) ->
            val now = SystemClock.uptimeMillis()
            val layout = list.layoutInfo
            val viewport = (layout.viewportEndOffset - layout.viewportStartOffset).coerceAtLeast(1)
            val rowSize = viewport / layout.visibleItemsInfo.size.coerceAtLeast(1)
            val distance = kotlin.math.abs((nextIndex - index).toLong() * rowSize + nextOffset - offset)
            if (scrolling && distance * 1000 > viewport.toLong() * 2 * (now - time).coerceAtLeast(1)) lastFast = now
            visible = scrolling && now - lastFast <= 200
            index = nextIndex
            offset = nextOffset
            time = now
            if (visible) {
                delay((200 - (now - lastFast)).coerceAtLeast(0))
                visible = false
            }
        }
    }
    if (visible && total > 1) {
        val color = MaterialTheme.colorScheme.primary
        Canvas(modifier) {
            val rows = list.layoutInfo.visibleItemsInfo.size
            if (rows < total) {
                val height = (size.height * rows / total).coerceIn(minOf(24.dp.toPx(), size.height), size.height)
                val fraction = (list.firstVisibleItemIndex.toFloat() / (total - rows)).coerceIn(0f, 1f)
                drawRect(color, Offset(0f, (size.height - height) * fraction), Size(size.width, height))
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
    val color = severityColors[event.level] ?: MaterialTheme.colorScheme.outline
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
            Text(highlight(expandedHit.text, query, expandedHit.active), fontFamily = FontFamily.Monospace)
            HorizontalDivider()
        }
        Text(highlight(message.text, query, message.active), fontFamily = FontFamily.Monospace,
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

private fun highlight(text: String, query: String, active: IntRange? = null) = buildAnnotatedString {
    if (query.isEmpty()) {
        append(text)
        return@buildAnnotatedString
    }
    var start = 0
    while (start < text.length) {
        val match = text.indexOf(query, start, ignoreCase = true)
        if (match < 0) break
        append(text.substring(start, match))
        start = match + query.length
        withStyle(SpanStyle(background = Color(0xFF725210), color = Color.White)) {
            append(text.substring(match, start))
        }
    }
    append(text.substring(start))
    if (active != null) {
        addStyle(SpanStyle(background = Color(0xFFFFCF5A), color = Color.Black), active.first, active.last + 1)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterSheet(model: ViewerModel, current: Filters, dismiss: () -> Unit, apply: (Filters) -> Unit) {
    var draft by remember { mutableStateOf(current) }
    var loggerSearch by remember { mutableStateOf("") }
    val loggers by produceState(emptyList()) { value = model.loggers() }
    val loggerNames = remember(loggers, draft.included, draft.excluded, loggerSearch) {
        (loggers + draft.included + draft.excluded).distinct().filter { it.contains(loggerSearch, true) }
            .sortedWith(compareBy<String> { it !in draft.included && it !in draft.excluded }.thenBy { it })
    }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().heightIn(max = 580.dp).padding(horizontal = 18.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { apply(Filters()) }) { Text(stringResource(R.string.reset)) }
                Button(onClick = { apply(draft) }) { Text(stringResource(R.string.apply)) }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            item {
                OutlinedTextField(draft.contains, { draft = draft.copy(contains = it.take(4096)) },
                    label = { Text(stringResource(R.string.contains)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.excludes, { draft = draft.copy(excludes = it.take(4096)) },
                    label = { Text(stringResource(R.string.exclude)) }, modifier = Modifier.fillMaxWidth())
            }
            items(severityColors.keys.toList()) { level ->
                MatchControl(level, level in draft.levels, level in draft.excludedLevels) { mode ->
                    draft = draft.copy(
                        levels = draft.levels.with(level, mode == MatchMode.INCLUDE),
                        excludedLevels = draft.excludedLevels.with(level, mode == MatchMode.EXCLUDE)
                    )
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
    Column(Modifier.fillMaxWidth()) {
        Text(name, style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            MatchMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(selected = mode == selected, onClick = { pick(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, MatchMode.entries.size)) {
                    Text(stringResource(mode.label))
                }
            }
        }
    }
}

private fun Set<String>.with(value: String, present: Boolean) = if (present) this + value else this - value

