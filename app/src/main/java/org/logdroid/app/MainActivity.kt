package org.logdroid.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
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

    fun closeSearch() {
        searchOpen = false
        query = ""
        model.updateQuery(query, filters)
    }

    BackHandler(enabled = searchOpen) { closeSearch() }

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

    Scaffold(topBar = {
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
            LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                items(entries.itemCount, key = entries.itemKey { "${state.session}:${it.id}" }) { index ->
                    val event = entries[index].takeIf { pages.session == state.session }
                    if (event == null) {
                        Spacer(Modifier.height(64.dp))
                    } else {
                        val hit = state.hit?.takeIf { it.row.eventId == event.id }
                        EventRow(model, event, query, pages.session, hit)
                        HorizontalDivider()
                    }
                }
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
private fun EventRow(model: ViewerModel, event: Event, query: String, session: String, hit: SearchHit?) {
    var expanded by remember(event) { mutableStateOf(false) }
    val message by produceState(TextWindow(""), event, expanded, session, if (expanded) null else hit, query) {
        value = model.text(event, expanded, session, hit.takeUnless { expanded }, query)
    }
    val expandedHit by produceState(TextWindow(""), event, expanded, session, hit, query) {
        value = if (expanded && hit != null) model.text(event, true, session, hit, query) else TextWindow("")
    }
    val color = severityColors[event.level] ?: MaterialTheme.colorScheme.outline
    val hasHeader = event.time.isNotEmpty()
    Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(12.dp)) {
        if (hasHeader) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).background(color, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(highlight(event.time, query), style = MaterialTheme.typography.labelMedium)
                if (expanded) Text("  ${event.level}", color = color)
            }
            Text(highlight(event.logger, query), style = MaterialTheme.typography.labelMedium)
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
    ModalBottomSheet(onDismissRequest = dismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 580.dp).padding(horizontal = 18.dp)) {
            item {
                OutlinedTextField(draft.contains, { draft = draft.copy(contains = it.take(4096)) },
                    label = { Text(stringResource(R.string.contains)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.excludes, { draft = draft.copy(excludes = it.take(4096)) },
                    label = { Text(stringResource(R.string.exclude)) }, modifier = Modifier.fillMaxWidth())
            }
            items(severityColors.keys.chunked(3)) { levels ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (level in levels) FilterChip(level in draft.levels,
                        { draft = draft.copy(levels = draft.levels.toggle(level)) }, { Text(level) })
                }
            }
            item {
                OutlinedTextField(loggerSearch, { loggerSearch = it }, label = { Text(stringResource(R.string.logger_name)) },
                    modifier = Modifier.fillMaxWidth())
            }
            items((loggers + draft.included + draft.excluded).distinct().filter { it.contains(loggerSearch, true) }) { name ->
                Column {
                    Text(name)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(name in draft.included, { draft = draft.copy(included = draft.included.toggle(name)) },
                            { Text(stringResource(R.string.include)) })
                        FilterChip(name in draft.excluded, { draft = draft.copy(excluded = draft.excluded.toggle(name)) },
                            { Text(stringResource(R.string.exclude)) })
                    }
                }
            }
            item {
                Row {
                    TextButton(onClick = { apply(Filters()) }) { Text(stringResource(R.string.reset)) }
                    Button(onClick = { apply(draft) }) { Text(stringResource(R.string.apply)) }
                }
            }
        }
    }
}

private fun Set<String>.toggle(value: String) = if (value in this) this - value else this + value

