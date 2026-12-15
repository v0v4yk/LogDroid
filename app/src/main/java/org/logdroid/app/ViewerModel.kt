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
    val count: Int = 0,
    val matches: Long = 0,
    val searching: Boolean = false,
    val bytes: Long = 0,
    val session: String = "",
    val revision: Long = 0,
    val hit: SearchHit? = null
)

data class SearchHit(val row: Selection, val ordinal: Long, val revision: Long, val session: String)

data class EventPages(val session: String, val rows: Flow<PagingData<Event>>)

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
    var filters = Filters()
        private set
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
    private var selected = false

    fun open(uri: Uri) = replace {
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
        try {
            stream.buffered().use { input ->
                currentCoroutineContext().ensureActive()
                readSource(input, state.value.name.orEmpty())
            }
        } finally {
            activeInput.compareAndSet(stream, null)
        }
    }

    private suspend fun readSource(input: java.io.BufferedInputStream, name: String) {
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
                mutableState.update { it.copy(entries = entries, busy = false, bytes = 0) }
            } else {
                importLog(input)
            }
    }

    fun openEntry(name: String) = replace(preserveArchive = true) {
        val copy = archive ?: return@replace
        mutableState.update { it.copy(entry = name, busy = true, count = 0, matches = 0, error = null, bytes = 0) }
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

    fun cancel() = replace(preserveArchive = state.value.entries.isNotEmpty()) {
        mutableState.update { it.copy(entry = null, busy = false, searching = false, count = 0, matches = 0, bytes = 0) }
    }

    private fun replace(preserveArchive: Boolean = false, action: suspend () -> Unit) {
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
                        mutableState.update { it.copy(busy = false, searching = false, count = 0,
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
        mutablePages.value = EventPages("", flowOf(PagingData.empty()))
        val db = database
        val path = content?.parentFile
        content = null
        database = null
        mutableState.update { it.copy(revision = it.revision + 1, hit = null) }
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
            updateQuery(query, filters)
        }
        val dao = db.events()
        var first = true
        val size = indexLog(input, file, { rows ->
            dao.insert(rows)
            if (first) {
                first = false
                Log.d("LogDroid", "First indexed batch: ${SystemClock.elapsedRealtime() - started} ms")
            }
        }) { bytes ->
            mutableState.update { it.copy(bytes = bytes) }
        }
        Log.d("LogDroid", "Log import: ${SystemClock.elapsedRealtime() - started} ms")
        return size
    }

    fun updateQuery(value: String, newFilters: Filters) {
        query = value
        filters = newFilters
        mutableState.update { it.copy(revision = it.revision + 1, matches = 0, hit = null) }
        val dao = database?.events() ?: return
        val file = content ?: return
        val session = file.parentFile?.name ?: return
        val previous = scanner
        previous?.cancel()
        counter?.cancel()
        selected = value.isNotEmpty() || newFilters.count > 0
        mutableState.update { it.copy(matches = 0, searching = selected) }
        if (!selected) {
            mutablePages.value = EventPages(session, Pager(pagingConfig) { dao.pages() }.flow)
            counter = viewModelScope.launch {
                dao.count().collect { count -> mutableState.update { it.copy(count = count) } }
            }
            return
        }
        val filterRows = newFilters.count > 0
        if (!filterRows) {
            mutablePages.value = EventPages(session, Pager(pagingConfig) { dao.pages() }.flow)
            counter = viewModelScope.launch {
                dao.count().collect { count -> mutableState.update { it.copy(count = count) } }
            }
        }
        scanner = viewModelScope.launch {
            try {
                delay(180)
                selectionLock.withLock {
                    dao.clearSelection()
                    if (filterRows) {
                        mutablePages.value = EventPages(session, Pager(pagingConfig) { dao.selectedPages() }.flow)
                        mutableState.update { it.copy(count = 0) }
                    }
                    scan(dao, file, value, newFilters, filterRows)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(error = (error as? LogError)?.resource ?: R.string.error_search) }
            }
            mutableState.update { it.copy(searching = false) }
        }
    }

    private suspend fun scan(dao: Events, file: File, value: String, filters: Filters, filterRows: Boolean) =
        withContext(Dispatchers.IO) {
            var last = 0L
            var visible = 0
            var matches = 0L
            while (true) {
                ensureActive()
                val importing = state.value.busy
                val events = dao.batch(last)
                if (events.isEmpty()) {
                    if (!importing) break
                    delay(120)
                    continue
                }
                val rows = RandomAccessFile(file, "r").use { input ->
                    events.mapNotNull { event ->
                        val occurrences = inspect(input, event, filters, value) ?: return@mapNotNull null
                        val position = visible++
                        matches += occurrences
                        if (occurrences > 0 || filterRows) Selection(position, event.id, occurrences > 0, occurrences) else null
                    }
                }
                if (rows.isNotEmpty()) {
                    checkSpace(root)
                    dao.select(rows)
                }
                last = events.last().id
                ensureActive()
                mutableState.update { it.copy(matches = matches, count = if (filterRows) visible else it.count) }
            }
        }

    suspend fun move(forward: Boolean): SearchHit? {
        val dao = database?.events() ?: return null
        val snapshot = state.value
        if (!selected || snapshot.matches == 0L) return null
        val current = snapshot.hit
        if (current != null) {
            val ordinal = current.ordinal + if (forward) 1 else -1
            if (ordinal in 1..current.row.occurrences) return current.copy(ordinal = ordinal)
        }
        val position = current?.row?.position
        val next = try {
            if (forward) dao.next(position) ?: dao.next(null)
            else dao.previous(position) ?: dao.previous(null)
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

    suspend fun loggers() = database?.events()?.loggers().orEmpty()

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

