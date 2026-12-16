package org.logdroid.app

import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.room.Room
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CheckedInputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

data class ViewerState(
    val name: String? = "",
    val entries: List<String> = emptyList(),
    val entry: String? = null,
    val busy: Boolean = false,
    val error: Int? = null,
    val totalCount: Int = 0,
    val matches: Long = 0,
    val searching: Boolean = false,
    val bytes: Long = 0,
    val session: String = "",
    val revision: Long = 0,
    val hit: SearchHit? = null
)

data class SearchHit(val row: Selection, val ordinal: Long, val revision: Long, val session: String)

data class EventPages(
    val session: String, val rows: Flow<PagingData<Event>>,
    val generation: Long = 0, val anchor: PageAnchor? = null
)
data class ScrollAnchor(val id: Long, val offset: Int)
data class ViewportAnchor(val generation: Long, val position: Int, val id: Long?, val offset: Int)
data class PageAnchor(val position: Int, val id: Long, val offset: Int)

class ViewerModel(application: Application) : AndroidViewModel(application) {
    private companion object {
        val cacheLock = Any()
        var swept = false
    }

    private val cache = File(application.cacheDir, "logs")
    private val root = File(cache, UUID.randomUUID().toString())
    private val resolver = application.contentResolver
    private val initialization = viewModelScope.async(Dispatchers.IO) {
        synchronized(cacheLock) {
            if (!swept) {
                cache.deleteRecursively()
                swept = true
            }
        }
        check(root.mkdirs() || root.isDirectory)
    }
    private val activeInput = AtomicReference<InputStream?>()
    private val activeOpen = AtomicReference<CancellationSignal?>()
    private val mutableState = MutableStateFlow(ViewerState())
    val state = mutableState.asStateFlow()
    private val mutablePages = MutableStateFlow(EventPages("", flowOf(PagingData.empty())))
    val pages = mutablePages.asStateFlow()
    internal val preferences = ViewerPreferences(application)
    private val mutableUpdate = MutableStateFlow<UpdateResult?>(null)
    internal val stableUpdate = mutableUpdate.asStateFlow()
    private var checkedAutomatically = false

    internal fun beginUpdateCheck(installed: String, manual: Boolean = false) {
        if (!manual && (checkedAutomatically || preferences.get("autoUpdate") != "on")) return
        if (mutableUpdate.value == UpdateResult.Checking) return
        if (!manual) checkedAutomatically = true
        mutableUpdate.value = UpdateResult.Checking
        viewModelScope.launch { mutableUpdate.value = checkStableUpdate(installed) }
    }

    private fun defaultFilters() = Filters(levels = levelsFrom(preferences.get("minimum")))

    private val mutableFilters = MutableStateFlow(defaultFilters())
    val activeFilters = mutableFilters.asStateFlow()
    private var filters: Filters
        get() = mutableFilters.value
        set(value) { mutableFilters.value = value }
    var query = ""
        private set
    private var archive: File? = null
    private var markedEntries: Map<String, MarkedZipEntry>? = null
    private var database: LogDatabase? = null
    private var content: File? = null
    private var importer: Job? = null
    private var scanner: Job? = null
    private var counter: Job? = null
    private val changes = kotlinx.coroutines.sync.Mutex()
    private val selectionLock = kotlinx.coroutines.sync.Mutex()
    private val pagingConfig = PagingConfig(pageSize = 48, jumpThreshold = 144)
    private var appliedFilters = Filters()
    private var matchGeneration: Long? = null
    private var pendingAnchor: ViewportAnchor? = null

    fun open(uri: Uri) = replace(resetFilters = true) {
        mutableState.value = ViewerState(busy = true)
        val signal = CancellationSignal()
        activeOpen.set(signal)
        val stream = try {
            currentCoroutineContext().ensureActive()
            val name = try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (_: SecurityException) {
                // Providers can allow opening a shared URI without allowing metadata queries.
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            mutableState.update { it.copy(name = name) }
            val descriptor = try {
                resolver.openAssetFileDescriptor(uri, "r", signal)
            } catch (_: java.io.FileNotFoundException) {
                null
            } catch (_: SecurityException) {
                null
            } ?: throw LogError(R.string.error_file_unavailable)
            try {
                descriptor.createInputStream()
            } catch (error: Exception) {
                descriptor.close()
                throw error
            }
        } finally {
            activeOpen.compareAndSet(signal, null)
        }
        activeInput.set(stream)
        val automatic = try {
            stream.buffered().use { input ->
                currentCoroutineContext().ensureActive()
                readSource(input, state.value.name.orEmpty())
            }
        } finally {
            activeInput.compareAndSet(stream, null)
        }
        automatic?.let { importEntry(it) }
    }

    private suspend fun readSource(input: java.io.BufferedInputStream, name: String): String? {
            input.mark(4)
            val signature = ByteArray(4)
            var length = 0
            while (length < signature.size) {
                val count = input.read(signature, length, signature.size - length)
                if (count < 0) break
                length += count
            }
            input.reset()
            val zipSignature = length == 4 && signature[0] == 80.toByte() && signature[1] == 75.toByte() &&
                ((signature[2] == 3.toByte() && signature[3] == 4.toByte()) ||
                    (signature[2] == 5.toByte() && signature[3] == 6.toByte()) ||
                    (signature[2] == 7.toByte() && signature[3] == 8.toByte()))
            if (name.endsWith(".zip", true) || zipSignature) {
                val started = SystemClock.elapsedRealtime()
                val copy = File(root, "source.zip")
                archive = copy
                var bytes = 0L
                val buffer = ByteArray(256 * 1024)
                try {
                    copy.outputStream().use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        bytes += size
                        checkLog(bytes <= MAX_BYTES, R.string.error_archive_size)
                        checkSpace(root)
                        output.write(buffer, 0, size)
                        mutableState.update { it.copy(bytes = bytes) }
                    }
                    }
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw LogError(R.string.error_archive_copy)
                }
                val marked = try {
                    validateZipCatalog(copy)
                } catch (_: IOException) {
                    throw LogError(R.string.error_zip_catalog_invalid)
                }
                val entries = marked?.map { it.name } ?: ZipFile(copy).use { zip ->
                    checkLog(zip.size() <= 20_000, R.string.error_archive_entries)
                    zip.entries().asSequence().filter { !it.isDirectory &&
                        isLogArchiveEntry(it.name) }
                        .map { it.name }.toList()
                }
                checkLog(entries.isNotEmpty(), R.string.error_archive_no_logs)
                checkLog(entries.size == entries.toSet().size, R.string.error_archive_duplicates)
                markedEntries = marked?.associateBy { it.name }
                Log.d("LogDroid", "ZIP copy and catalog: ${SystemClock.elapsedRealtime() - started} ms")
                mutableState.update { it.copy(entries = entries, busy = entries.size == 1, bytes = 0) }
                return entries.singleOrNull()
            } else {
                importLog(input)
                return null
            }
    }

    fun openEntry(name: String) = replace(preserveArchive = true, resetFilters = true) {
        importEntry(name)
    }

    private suspend fun importEntry(name: String) {
        val copy = archive ?: throw LogError(R.string.error_archive_entry_unavailable)
        mutableState.update { it.copy(entry = name, busy = true, totalCount = 0, matches = 0, error = null, bytes = 0) }
        try {
            val marked = markedEntries
            if (marked != null) {
                val entry = marked[name] ?: throw LogError(R.string.error_archive_entry_unavailable)
                checkLog(entry.size in 0..MAX_BYTES, R.string.error_log_size)
                val source = try {
                    entry.open(copy)
                } catch (_: IOException) {
                    throw LogError(R.string.error_zip_invalid)
                }
                importZipEntry(source, entry.size, entry.crc)
            } else {
                ZipFile(copy).use { zip ->
                    val entry = zip.getEntry(name) ?: throw LogError(R.string.error_archive_entry_unavailable)
                    checkLog(entry.size in 0..MAX_BYTES, R.string.error_log_size)
                    importZipEntry(zip.getInputStream(entry), entry.size, entry.crc)
                }
            }
        } catch (_: java.util.zip.ZipException) {
            throw LogError(R.string.error_zip_invalid)
        }
    }

    private suspend fun importZipEntry(source: InputStream, size: Long, crc: Long) {
        val context = currentCoroutineContext()
        val checkedSource = object : FilterInputStream(source) {
            override fun read(): Int = readEntryBytes { super.read() }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                readEntryBytes { super.read(bytes, offset, length) }

            private inline fun readEntryBytes(read: () -> Int): Int = try {
                read()
            } catch (_: IOException) {
                context.ensureActive()
                throw LogError(R.string.error_zip_invalid)
            }
        }
        CheckedInputStream(checkedSource, CRC32()).use { input ->
            val bytes = importLog(input)
            checkLog(bytes == size && input.checksum.value == crc, R.string.error_zip_invalid)
        }
    }

    fun cancel() = replace(preserveArchive = state.value.entries.size > 1) {
        mutableState.update { it.copy(entries = it.entries.takeIf { list -> list.size > 1 }.orEmpty(),
            entry = null, busy = false, searching = false, totalCount = 0, matches = 0, bytes = 0) }
    }

    fun closeLog() = replace(resetFilters = true, clearViewer = true) {}

    private fun replace(
        preserveArchive: Boolean = false,
        resetFilters: Boolean = false,
        clearViewer: Boolean = false,
        action: suspend () -> Unit
    ) {
        viewModelScope.launch {
            changes.lock()
            try {
                importer?.cancel()
                withContext(Dispatchers.IO) {
                    try {
                        activeOpen.getAndSet(null)?.cancel()
                        activeInput.getAndSet(null)?.close()
                    } catch (_: java.io.IOException) {
                        // The import coroutine owns the error and closes the stream as it unwinds.
                    }
                }
                importer?.join()
                clearLog()
                if (resetFilters) filters = defaultFilters()
                if (clearViewer) {
                    query = ""
                    mutableState.value = ViewerState()
                }
                importer = viewModelScope.launch(Dispatchers.IO) {
                    try {
                        initialization.await()
                        if (!preserveArchive) {
                            archive?.delete()
                            archive = null
                            markedEntries = null
                        }
                        action()
                        mutableState.update { it.copy(busy = false) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        withContext(Dispatchers.Main) { clearLog() }
                        if (!preserveArchive) {
                            archive?.delete()
                            archive = null
                            markedEntries = null
                        }
                        mutableState.update { it.copy(busy = false, searching = false, totalCount = 0,
                            matches = 0, error = when (error) {
                                is LogError -> error.resource
                                is java.util.zip.ZipException -> R.string.error_zip_invalid
                                else -> R.string.error_open
                            }) }
                    }
                }
            } finally {
                changes.unlock()
            }
        }
    }

    private suspend fun clearLog() {
        counter?.cancel()
        mutablePages.value = EventPages("", flowOf(PagingData.empty()))
        val db = database
        val path = content?.parentFile
        content = null
        database = null
        appliedFilters = Filters()
        matchGeneration = null
        pendingAnchor = null
        mutableState.update { it.copy(session = "", revision = it.revision + 1, hit = null, totalCount = 0) }
        scanner?.cancelAndJoin()
        counter?.cancelAndJoin()
        selectionLock.withLock { db?.close() }
        withContext(Dispatchers.IO) { path?.deleteRecursively() }
    }

    private suspend fun importLog(input: java.io.InputStream): Long {
        val started = SystemClock.elapsedRealtime()
        val directory = File(root, UUID.randomUUID().toString()).apply { check(mkdir()) }
        val file = File(directory, "content")
        val db = Room.databaseBuilder(getApplication(), LogDatabase::class.java, File(directory, "index.db").path)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        withContext(Dispatchers.Main) {
            database = db
            content = file
            mutableState.update { it.copy(session = directory.name) }
            counter = viewModelScope.launch {
                db.events().count().collect { count ->
                    mutableState.update { if (it.session == directory.name) it.copy(totalCount = count) else it }
                }
            }
            updateQuery(query, filters)
        }
        val dao = db.events()
        var first = true
        var readNanos = 0L
        var indexNanos = 0L
        val measuredInput = object : FilterInputStream(input) {
            override fun read(): Int {
                val start = SystemClock.elapsedRealtimeNanos()
                return super.read().also { readNanos += SystemClock.elapsedRealtimeNanos() - start }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val start = SystemClock.elapsedRealtimeNanos()
                return super.read(buffer, offset, length).also {
                    readNanos += SystemClock.elapsedRealtimeNanos() - start
                }
            }
        }
        val xmlTiming = XmlImportTiming()
        val size = indexLog(measuredInput, file, { rows ->
            val start = SystemClock.elapsedRealtimeNanos()
            dao.insert(rows)
            indexNanos += SystemClock.elapsedRealtimeNanos() - start
            if (first) {
                first = false
                Log.d("LogDroid", "First indexed batch: ${SystemClock.elapsedRealtime() - started} ms")
            }
        }, { bytes ->
            mutableState.update { it.copy(bytes = bytes) }
        }, xmlTiming)
        val totalMs = SystemClock.elapsedRealtime() - started
        val readMs = readNanos / 1_000_000
        val indexMs = indexNanos / 1_000_000
        Log.d("LogDroid", "Log import: total=$totalMs ms, read/inflate=$readMs ms, " +
            "Room=$indexMs ms, decode/cache=${(totalMs - readMs - indexMs).coerceAtLeast(0)} ms")
        if (xmlTiming.parseAndPublishNanos > 0) {
            fun millis(nanos: Long) = nanos.coerceAtLeast(0) / 1_000_000
            val parser = xmlTiming.parseAndPublishNanos - xmlTiming.inputNanos - xmlTiming.handlerNanos
            val prepare = xmlTiming.handlerNanos - xmlTiming.cacheWriteNanos - indexNanos
            Log.d("LogDroid", "XML import timing: SAX=${millis(parser)} ms, " +
                "input+guard=${millis(xmlTiming.inputNanos)} ms, prepare+encode=${millis(prepare)} ms, " +
                "cache writes=${millis(xmlTiming.cacheWriteNanos)} ms, Room=$indexMs ms, total=$totalMs ms")
        }
        return size
    }

    fun updateSearch(value: String) = updateQuery(value, filters)

    fun applyFilters(session: String, newFilters: Filters, anchor: ViewportAnchor?) {
        if (state.value.session != session || (session.isNotEmpty() && content?.parentFile?.name != session)) return
        updateQuery(query, newFilters, anchor)
    }

    fun updateQuery(value: String, newFilters: Filters, anchor: ViewportAnchor? = null) {
        if (newFilters != filters || anchor != null) pendingAnchor = anchor
        query = value
        filters = newFilters
        val revision = state.value.revision + 1
        mutableState.update { it.copy(revision = revision, matches = 0, hit = null,
            error = it.error.takeUnless { error -> error == R.string.error_search }) }
        val dao = database?.events() ?: return
        val file = content ?: return
        val session = file.parentFile?.name ?: return
        scanner?.cancel()
        matchGeneration = null
        // A new session with active filters has no rows until its filtered page is ready.
        if (pages.value.session != session && newFilters.count == 0) publishUnfiltered(dao, session, null)
        val changeRows = newFilters.activeMessageExclusions != appliedFilters.activeMessageExclusions ||
            newFilters.copy(messageExclusions = emptyMap()) != appliedFilters.copy(messageExclusions = emptyMap())
        if (!changeRows) {
            appliedFilters = newFilters
            pendingAnchor = null
        }
        if (!changeRows && value.isEmpty()) {
            mutableState.update { it.copy(searching = false) }
            return
        }
        mutableState.update { it.copy(searching = true) }
        scanner = viewModelScope.launch {
            try {
                if (value.isNotEmpty()) delay(120)
                selectionLock.withLock {
                    val restore = pendingAnchor?.let { viewport ->
                        val id = viewport.id ?: if (viewport.generation == 0L) {
                            dao.eventAt(viewport.position)
                        } else {
                            dao.selectedEventAt(viewport.generation, viewport.position)
                        }
                        id?.let { ScrollAnchor(it, viewport.offset) }
                    }
                    dao.pruneSelections(pages.value.generation)
                    if (changeRows && newFilters.count == 0) {
                        val target = restore?.let { PageAnchor(dao.positionBefore(it.id), it.id, it.offset) }
                        ensureActive()
                        publishUnfiltered(dao, session, target)
                        appliedFilters = newFilters
                        pendingAnchor = null
                    }
                    val materialize = changeRows && newFilters.count > 0
                    if (!materialize && value.isEmpty()) return@withLock
                    if (!materialize) matchGeneration = revision
                    val matches = scan(dao, file, value, newFilters, revision, materialize)
                    if (materialize) {
                        val target = restore?.let { filteredAnchor(dao, revision, it) }
                        ensureActive()
                        appliedFilters = newFilters
                        pendingAnchor = null
                        mutablePages.value = EventPages(session,
                            Pager(pagingConfig, initialKey = target?.position) { dao.selectedPages(revision) }.flow,
                            revision, target)
                        mutableState.update { it.copy(matches = matches) }
                        matchGeneration = revision
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                filters = appliedFilters
                pendingAnchor = null
                mutableState.update { it.copy(error = (error as? LogError)?.resource ?: R.string.error_search) }
            }
            mutableState.update { it.copy(searching = false) }
        }
    }

    private fun publishUnfiltered(dao: Events, session: String, anchor: PageAnchor?) {
        mutablePages.value = EventPages(session,
            Pager(pagingConfig, initialKey = anchor?.position) { dao.pages() }.flow, anchor = anchor)
    }

    private suspend fun filteredAnchor(dao: Events, generation: Long, anchor: ScrollAnchor): PageAnchor? {
        val after = dao.atOrAfter(generation, anchor.id)
        val before = dao.before(generation, anchor.id)
        val closest = when {
            after == null -> before
            before == null || after.eventId - anchor.id <= anchor.id - before.eventId -> after
            else -> before
        }
        return closest?.let { PageAnchor(it.position, it.eventId, if (it.eventId == anchor.id) anchor.offset else 0) }
    }

    private suspend fun scan(dao: Events, file: File, value: String, filters: Filters, generation: Long, materialize: Boolean) =
        withContext(Dispatchers.IO) {
            var last = 0L
            var visible = 0
            var matches = 0L
            val matcher = EventTextMatcher(filters, value)
            var input: RandomAccessFile? = null
            try {
                while (true) {
                    ensureActive()
                    val importing = state.value.busy
                    val events = dao.batch(last)
                    if (events.isEmpty()) {
                        if (!importing) break
                        delay(120)
                        continue
                    }
                    val reader = if (matcher.needsText) input ?: RandomAccessFile(file, "r").also { input = it } else null
                    val rows = events.mapNotNull { event ->
                        if (!filters.accepts(event)) return@mapNotNull null
                        val occurrences = if (reader == null) 0L else matcher.inspect(reader, event)
                        if (occurrences == null) return@mapNotNull null
                        val position = visible++
                        matches += occurrences
                        if (occurrences > 0 || materialize) Selection(generation, position, event.id, occurrences > 0, occurrences) else null
                    }
                    if (rows.isNotEmpty()) {
                        checkSpace(root)
                        dao.select(rows)
                    }
                    last = events.last().id
                    ensureActive()
                    if (!materialize) {
                        mutableState.update { if (it.revision == generation) it.copy(matches = matches) else it }
                    }
                }
            } finally {
                input?.close()
            }
            matches
        }

    suspend fun move(forward: Boolean): SearchHit? {
        val dao = database?.events() ?: return null
        val snapshot = state.value
        val generation = matchGeneration ?: return null
        if (generation != snapshot.revision || snapshot.matches == 0L) return null
        val current = snapshot.hit
        if (current != null) {
            val ordinal = current.ordinal + if (forward) 1 else -1
            if (ordinal in 1..current.row.occurrences) return current.copy(ordinal = ordinal)
        }
        val position = current?.row?.position
        val next = try {
            if (forward) dao.next(generation, position) ?: dao.next(generation, null)
            else dao.previous(generation, position) ?: dao.previous(generation, null)
        } catch (_: IllegalStateException) {
            return null
        } ?: return null
        return SearchHit(next, if (forward) 1 else next.occurrences, snapshot.revision, snapshot.session)
    }

    fun navigatedTo(hit: SearchHit) {
        mutableState.update { if (it.revision == hit.revision && it.session == hit.session) it.copy(hit = hit) else it }
    }

    internal suspend fun text(event: Event, expanded: Boolean, session: String, hit: SearchHit?, search: String): TextWindow {
        val file = content?.takeIf { it.parentFile?.name == session } ?: return TextWindow("")
        return withContext(Dispatchers.IO) {
            try {
                if (hit != null && search.isNotEmpty()) {
                    RandomAccessFile(file, "r").use { matchWindow(it, event, search, hit.ordinal) }
                } else {
                    preview(file, event, if (expanded) 131072 else 1024)
                }
            } catch (_: java.io.IOException) {
                TextWindow("")
            }
        }
    }

    fun observeLoggers(session: String): Flow<List<String>> = flow {
        val db = database ?: return@flow
        while (database === db && state.value.session == session) {
            val before = state.value
            val loggers = db.events().loggers()
            if (database !== db) break
            emit(loggers)
            if (!before.busy) break

            // DISTINCT scans the events table. Refresh after visible import progress, not every batch.
            delay(750)
            state.first { it.session != session || !it.busy || it.totalCount != before.totalCount }
        }
    }.catch { error ->
        if (state.value.session == session && content?.parentFile?.name == session) throw error
    }.distinctUntilChanged()

    internal suspend fun copyText(events: Collection<Event>, session: String): String? {
        val file = content?.takeIf { it.parentFile?.name == session } ?: throw java.io.IOException()
        return withContext(Dispatchers.IO) {
            RandomAccessFile(file, "r").use { clipboardText(it, events) }
        }
    }

    override fun onCleared() {
        val jobs = listOfNotNull(initialization, importer, scanner, counter)
        val db = database
        jobs.forEach { it.cancel() }
        CoroutineScope(Dispatchers.IO).launch {
            activeOpen.getAndSet(null)?.cancel()
            try {
                activeInput.getAndSet(null)?.close()
            } catch (_: java.io.IOException) {
                // Continue cache cleanup after the cancelled import unwinds.
            }
            jobs.joinAll()
            selectionLock.withLock { db?.close() }
            root.deleteRecursively()
        }
        super.onCleared()
    }
}

