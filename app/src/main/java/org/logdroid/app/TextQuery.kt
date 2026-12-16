package org.logdroid.app

import java.io.InputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class Filters(
    val contains: String = "",
    val messageExclusions: Map<String, Boolean> = emptyMap(),
    val levels: Set<String> = emptySet(),
    val included: Set<String> = emptySet(),
    val excluded: Set<String> = emptySet(),
    val excludedLevels: Set<String> = emptySet()
) {
    internal val activeMessageExclusions = messageExclusions.filter { (text, enabled) -> enabled && text.isNotEmpty() }
    val count get() = listOf(contains.isNotEmpty(), activeMessageExclusions.isNotEmpty(), levels.isNotEmpty(),
        included.isNotEmpty(), excluded.isNotEmpty(), excludedLevels.isNotEmpty()).count { it }

    fun accepts(event: Event) = event.level !in excludedLevels && (levels.isEmpty() || event.level in levels) &&
        (included.isEmpty() || event.logger in included) && event.logger !in excluded
}

internal const val CLIPBOARD_CHAR_LIMIT = 128 * 1024

internal suspend fun clipboardText(input: RandomAccessFile, events: Collection<Event>): String? {
    val result = StringBuilder()
    val buffer = CharArray(4096)
    for (event in events.sortedBy { it.id }) {
        currentCoroutineContext().ensureActive()
        if (result.isNotEmpty() && result.last() != '\n') result.append('\n')
        if (event.time.isNotEmpty() && event.messageOffset > event.offset) result.append(event.time).append(": ")
        val end = Math.addExact(event.offset, event.length)
        require(event.messageOffset in event.offset..end && end <= input.length())
        val message = reader(input, event.messageOffset, end)
        val raw = StringBuilder()
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = message.read(buffer)
            if (count < 0) break
            if (raw.length + count > CLIPBOARD_CHAR_LIMIT) return null
            raw.append(buffer, 0, count)
        }
        result.append(renderLogMarkup(raw.toString()).text)
        if (result.length > CLIPBOARD_CHAR_LIMIT) return null
    }
    return result.toString()
}

internal class Substring(pattern: String, private val countAll: Boolean = false) {
    private val needle = pattern.map(::fold)
    private val prefix = IntArray(needle.size)
    private var length = 0
    var occurrences = 0L
        private set
    val found get() = needle.isEmpty() || occurrences > 0

    init {
        var common = 0
        for (i in 1 until needle.size) {
            while (common > 0 && needle[i] != needle[common]) common = prefix[common - 1]
            if (needle[i] == needle[common]) common++
            prefix[i] = common
        }
    }

    fun reset() {
        length = 0
        occurrences = 0
    }

    fun accept(value: Char) {
        if (needle.isEmpty() || found && !countAll) return
        val symbol = fold(value)
        while (length > 0 && needle[length] != symbol) length = prefix[length - 1]
        if (needle[length] == symbol) length++
        if (length == needle.size) {
            occurrences++
            length = 0
        }
    }

    private fun fold(value: Char) = value.uppercaseChar().lowercaseChar()
}

internal suspend fun inspect(input: RandomAccessFile, event: Event, filters: Filters, query: String): Long? {
    if (!filters.accepts(event)) return null
    return EventTextMatcher(filters, query).inspect(input, event)
}

internal class EventTextMatcher(filters: Filters, private val query: String) {
    private val has = Substring(filters.contains)
    private val excludes = filters.activeMessageExclusions.keys.map { Substring(it) }.toTypedArray()
    private val search = Substring(query, countAll = true)
    private val needsMessage = filters.contains.isNotEmpty() || excludes.isNotEmpty()
    val needsText = query.isNotEmpty() || needsMessage
    private val buffer = CharArray(4096)

    suspend fun inspect(input: RandomAccessFile, event: Event): Long? {
        if (!needsText) return 0
        has.reset()
        search.reset()
        for (exclude in excludes) exclude.reset()
        val end = Math.addExact(event.offset, event.length)
        require(event.messageOffset in event.offset..end && end <= input.length())

        val hasHeader = needsMessage && query.isNotEmpty() && event.offset < event.messageOffset
        // A malformed source header can leave the indexed boundary inside a UTF-8 character.
        // Preserve whole-event decoding for search in that case.
        val searchSeparately = hasHeader && scanSearch(input, event.offset, event.messageOffset) == '\uFFFD'
        if (searchSeparately) search.reset()

        val message = reader(input, if (needsMessage) event.messageOffset else event.offset, end)
        val searchMessage = query.isNotEmpty() && !searchSeparately
        while (searchMessage || !has.found || excludes.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val count = message.read(buffer)
            if (count < 0) break
            for (i in 0 until count) {
                val symbol = buffer[i]
                for (exclude in excludes) {
                    exclude.accept(symbol)
                    if (exclude.found) return null
                }
                has.accept(symbol)
                if (searchMessage) search.accept(symbol)
            }
        }
        if (!has.found) return null
        if (searchSeparately) scanSearch(input, event.offset, end)
        return search.occurrences
    }

    private suspend fun scanSearch(input: RandomAccessFile, start: Long, end: Long): Char? {
        val text = reader(input, start, end)
        var last: Char? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = text.read(buffer)
            if (count < 0) return last
            for (i in 0 until count) search.accept(buffer[i])
            if (count > 0) last = buffer[count - 1]
        }
    }
}

internal data class TextWindow(
    val text: String,
    val active: IntRange? = null,
    val truncated: Boolean = false
)

internal suspend fun matchWindow(input: RandomAccessFile, event: Event, query: String, ordinal: Long): TextWindow {
    val end = Math.addExact(event.offset, event.length)
    require(event.offset in 0..end && end <= input.length())
    val reader = reader(input, event.offset, end)
    val matcher = Substring(query, countAll = true)
    val window = CharArray(query.length + 96)
    var consumed = 0L
    val buffer = CharArray(4096)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = reader.read(buffer)
        if (count < 0) return TextWindow("")
        for (i in 0 until count) {
            window[(consumed++ % window.size).toInt()] = buffer[i]
            matcher.accept(buffer[i])
            if (matcher.occurrences != ordinal) continue
            val start = maxOf(0, consumed - window.size)
            val matchEnd = (consumed - start).toInt() + if (start > 0) 1 else 0
            val text = buildString {
                if (start > 0) append("…")
                for (index in start until consumed) append(window[(index % window.size).toInt()])
                append(buffer, i + 1, minOf(320, count - i - 1))
            }
            return TextWindow(text, matchEnd - query.length until matchEnd)
        }
    }
}

private fun reader(input: RandomAccessFile, start: Long, end: Long): java.io.Reader {
    input.seek(start)
    val slice = object : InputStream() {
        override fun read(): Int = if (input.filePointer < end) input.read() else -1
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val remaining = end - input.filePointer
            return if (remaining == 0L) -1 else input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
        }
    }
    return slice.reader(Charsets.UTF_8)
}

