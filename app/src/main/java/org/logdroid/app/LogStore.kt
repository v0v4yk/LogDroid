package org.logdroid.app

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.RoomDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Entity
data class Event(
    @PrimaryKey val id: Long,
    val offset: Long,
    val length: Long,
    val messageOffset: Long,
    val time: String,
    val level: String,
    val logger: String
)

@Dao
interface Events {
    @Insert fun insert(events: List<Event>)
    @Query("SELECT * FROM Event ORDER BY id") fun pages(): PagingSource<Int, Event>
    @Query("SELECT * FROM Event WHERE id > :after ORDER BY id LIMIT 256")
    suspend fun batch(after: Long): List<Event>
    @Query("SELECT COUNT(*) FROM Event") fun count(): kotlinx.coroutines.flow.Flow<Int>
    @Query("SELECT DISTINCT logger FROM Event WHERE logger != '' ORDER BY logger LIMIT 2000")
    suspend fun loggers(): List<String>
    @Query("SELECT * FROM Event WHERE id = :id") suspend fun get(id: Long): Event?
    @Query("SELECT COUNT(*) FROM Event WHERE id < :id") suspend fun positionBefore(id: Long): Int
    @Query("SELECT id FROM Event ORDER BY id LIMIT 1 OFFSET :position")
    suspend fun eventAt(position: Int): Long?
    @Query("SELECT eventId FROM Selection WHERE generation = :generation AND position = :position")
    suspend fun selectedEventAt(generation: Long, position: Int): Long?
    @Insert suspend fun select(rows: List<Selection>)
    @Query("DELETE FROM Selection WHERE generation != :keep") suspend fun pruneSelections(keep: Long)
    @RawQuery(observedEntities = [Event::class])
    fun selectedPages(query: SupportSQLiteQuery): PagingSource<Int, Event>
    @Query("SELECT * FROM Selection WHERE generation = :generation AND eventId >= :id ORDER BY eventId LIMIT 1")
    suspend fun atOrAfter(generation: Long, id: Long): Selection?
    @Query("SELECT * FROM Selection WHERE generation = :generation AND eventId < :id ORDER BY eventId DESC LIMIT 1")
    suspend fun before(generation: Long, id: Long): Selection?
    @Query("SELECT * FROM Selection WHERE generation = :generation AND matched AND (:position IS NULL OR position > :position) ORDER BY position LIMIT 1")
    suspend fun next(generation: Long, position: Int?): Selection?
    @Query("SELECT * FROM Selection WHERE generation = :generation AND matched AND (:position IS NULL OR position < :position) ORDER BY position DESC LIMIT 1")
    suspend fun previous(generation: Long, position: Int?): Selection?
}

// A published generation is immutable. Pending selection inserts must not
// invalidate the PagingSource that displays the previous generation.
internal fun Events.selectedPages(generation: Long) = selectedPages(SimpleSQLiteQuery(
    "SELECT Event.* FROM Selection JOIN Event ON Event.id = Selection.eventId WHERE Selection.generation = ? ORDER BY Selection.position",
    arrayOf(generation)
))

@Entity(primaryKeys = ["generation", "position"], indices = [
    androidx.room.Index(value = ["generation", "eventId"]),
    androidx.room.Index(value = ["generation", "matched", "position"])
])
data class Selection(val generation: Long, val position: Int, val eventId: Long, val matched: Boolean, val occurrences: Long)

@Database(entities = [Event::class, Selection::class], version = 2, exportSchema = false)
abstract class LogDatabase : RoomDatabase() {
    abstract fun events(): Events
}

internal data class Header(val time: String, val level: String, val logger: String, val messageIndex: Int)

internal object PatternLayoutParser {
    private const val time = """(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}[,.]\d{3})"""
    private const val level = "(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)"
    private val layouts = listOf(
        Regex("""^${time}\s+(?:\[[^]]*]\s+)?${level}\s+(\S+)\s+-\s"""),
        Regex("""^${level}\s+${time}\s+(?:\[[^]]*]\s+)?(\S+)\s+-\s""")
    )

    fun parse(line: String): Header? {
        layouts.forEachIndexed { index, layout ->
            val match = layout.find(line) ?: return@forEachIndexed
            val groups = match.groupValues
            return Header(groups[1 + index], groups[2 - index], groups[3], match.range.last + 1)
        }
        return null
    }
}

internal const val GIB = 1024L * 1024 * 1024
internal const val MAX_BYTES = 3 * GIB
internal const val RESERVE = GIB / 8
internal const val MAX_EVENTS = 12_000_000L

internal fun checkSpace(directory: File) {
    checkLog(directory.usableSpace > RESERVE, R.string.error_no_space)
}

internal suspend fun indexLog(
    source: InputStream,
    target: File,
    insert: (List<Event>) -> Unit,
    progress: (Long) -> Unit,
    timing: XmlImportTiming? = null
): Long {
    val input = source.buffered(64 * 1024)
    val xml = detectLog4jXml(input)
    return if (xml == null) indexTextLog(input, target, insert, progress)
    else indexLog4jXml(input, xml, target, insert, progress, timing)
}

private suspend fun indexTextLog(
    source: InputStream,
    target: File,
    insert: (List<Event>) -> Unit,
    progress: (Long) -> Unit
): Long {
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    val prefix = ByteArray(4096)
    var prefixSize = 0
    val pending = ArrayList<Event>(128)
    var position = 0L
    var lineStart = 0L
    var nextId = 1L
    var open: Event? = null
    // Decide the format from the first nonblank line.
    var structured: Boolean? = null

    fun finish(end: Long) {
        open?.let { pending.add(it.copy(length = end - it.offset)) }
        open = null
    }

    fun line(end: Long) {
        val bomSize = if (lineStart == 0L && prefixSize >= 3 &&
            prefix[0] == 0xEF.toByte() && prefix[1] == 0xBB.toByte() && prefix[2] == 0xBF.toByte()) 3 else 0
        val text = String(prefix, bomSize, prefixSize - bomSize, Charsets.UTF_8)
        val header = PatternLayoutParser.parse(text)
        if (structured == null && text.isNotBlank()) structured = header != null
        if (header != null && structured == true || structured != true || open == null) {
            finish(lineStart)
            checkLog(nextId <= MAX_EVENTS, R.string.error_entry_limit)
            val fields = header.takeIf { structured == true }
            val encodedHeader = fields?.let { text.take(it.messageIndex).toByteArray(Charsets.UTF_8) }
            // Replacement characters in malformed headers can change the byte length after decoding.
            val messageOffset = if (encodedHeader != null && bomSize + encodedHeader.size <= prefixSize &&
                encodedHeader.indices.all { prefix[bomSize + it] == encodedHeader[it] }) {
                bomSize + encodedHeader.size
            } else 0
            open = Event(nextId++, lineStart, 0, lineStart + messageOffset,
                fields?.time.orEmpty(), fields?.level.orEmpty(), fields?.logger.orEmpty())
        }
        prefixSize = 0
        lineStart = end
    }

    target.outputStream().use { output ->
        while (true) {
            context.ensureActive()
            val size = source.read(buffer)
            if (size < 0) break
            checkLog(position + size <= MAX_BYTES, R.string.error_log_size)
            checkSpace(target.parentFile!!)
            output.write(buffer, 0, size)
            for (index in 0 until size) {
                val value = buffer[index].toInt() and 255
                if (value == 10) line(position + index + 1)
                else if (prefixSize < prefix.size) prefix[prefixSize++] = buffer[index]
            }
            position += size
            progress(position)
            if (pending.size >= 128) {
                output.flush()
                insert(pending.toList())
                pending.clear()
            }
        }
        if (lineStart != position) line(position)
        finish(position)
        output.flush()
        if (pending.isNotEmpty()) insert(pending.toList())
    }
    return position
}

internal fun preview(file: File, event: Event, maxBytes: Int = 8192): TextWindow =
    RandomAccessFile(file, "r").use { input ->
        val end = Math.addExact(event.offset, event.length)
        require(event.messageOffset in event.offset..end && end <= input.length())
        val remaining = end - event.messageOffset
        val bytes = ByteArray(minOf(maxBytes.toLong(), remaining).toInt())
        input.seek(event.messageOffset)
        input.readFully(bytes)
        TextWindow(bytes.toString(Charsets.UTF_8).trimEnd('\r', '\n'), truncated = remaining > maxBytes)
    }

