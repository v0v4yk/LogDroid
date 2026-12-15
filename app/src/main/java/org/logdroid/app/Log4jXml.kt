package org.logdroid.app

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.SequenceInputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private const val EVENT = "log4j:event"
private const val EVENT_SET = "log4j:eventSet"
private const val ROOT = "logdroid-fragments"
private const val PROGRESS_INTERVAL = 256 * 1024L
private const val MAX_MARKUP_BYTES = 256 * 1024
private val eventStart = Regex("""<log4j:event(?:Set)?(?=[\s/>])""")

// Return the number of source bytes to omit before adding the synthetic root.
internal fun detectLog4jXml(input: BufferedInputStream): Int? {
    val prefix = ByteArray(4096)
    input.mark(prefix.size)
    var length = 0
    while (length < prefix.size) {
        val count = input.read(prefix, length, prefix.size - length)
        if (count < 0) break
        length += count
    }
    input.reset()
    // Latin-1 keeps character indices equal to source byte offsets.
    val text = String(prefix, 0, length, Charsets.ISO_8859_1)
    val bom = if (text.startsWith("\u00ef\u00bb\u00bf")) 3 else 0
    val first = text.indexOfFirstFrom(bom)
    var skipped = bom
    if (text.startsWith("<?xml", first) && text.getOrNull(first + 5)?.isWhitespace() == true) {
        val end = text.indexOf("?>", first + 5)
        if (end < 0) return null
        skipped = end + 2
    }
    var candidate = text.indexOfFirstFrom(skipped)
    while (true) {
        val terminator = when {
            text.startsWith("<!--", candidate) -> "-->"
            text.startsWith("<?", candidate) -> "?>"
            else -> break
        }
        val end = text.indexOf(terminator, candidate + if (terminator == "-->") 4 else 2)
        if (end < 0) return null
        candidate = text.indexOfFirstFrom(end + terminator.length)
    }
    return skipped.takeIf { eventStart.matchAt(text, candidate) != null }
}

private fun String.indexOfFirstFrom(start: Int): Int {
    var index = start
    while (index < length && this[index].isWhitespace()) index++
    return index
}

internal suspend fun indexLog4jXml(
    input: InputStream,
    skipped: Int,
    target: File,
    insert: (List<Event>) -> Unit,
    progress: (Long) -> Unit
): Long {
    val context = currentCoroutineContext()
    val source = XmlSource(input, context, progress)
    repeat(skipped) { checkLog(source.read() >= 0, R.string.error_log_xml_invalid) }
    // Log4j can emit consecutive event elements without a document root. Any source
    // DOCTYPE would be inside this root, where XML syntax forbids it.
    val document = SequenceInputStream(Collections.enumeration(listOf(
        ByteArrayInputStream("<$ROOT xmlns:log4j=\"http://jakarta.apache.org/log4j/\">".toByteArray()),
        source,
        ByteArrayInputStream("</$ROOT>".toByteArray())
    )))
    target.outputStream().buffered(64 * 1024).use { output ->
        val cache = XmlCache(output, target.parentFile!!)
        val handler = Log4jHandler(context, cache, insert)
        val reader = SAXParserFactory.newInstance().newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.setEntityResolver { _, _ -> throw SAXException("External XML entities are disabled") }
        try {
            reader.parse(InputSource(document).apply { encoding = "UTF-8" })
        } catch (_: SAXException) {
            context.ensureActive()
            throw LogError(R.string.error_log_xml_invalid)
        }
        handler.publish()
    }
    progress(source.bytes)
    return source.bytes
}

private class XmlSource(
    input: InputStream,
    private val context: CoroutineContext,
    private val progress: (Long) -> Unit
) : FilterInputStream(input) {
    private val markup = XmlMarkupLimit()
    var bytes = 0L
        private set
    private var nextUpdate = PROGRESS_INTERVAL

    override fun read(): Int {
        context.ensureActive()
        return super.read().also {
            if (it >= 0) {
                advance(1)
                markup.accept(it.toByte())
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        context.ensureActive()
        return super.read(buffer, offset, length).also { count ->
            if (count > 0) {
                advance(count)
                for (index in offset until offset + count) markup.accept(buffer[index])
            }
        }
    }

    private fun advance(count: Int) {
        bytes += count
        checkLog(bytes <= MAX_BYTES, R.string.error_log_size)
        if (bytes >= nextUpdate) {
            progress(bytes)
            nextUpdate = bytes + PROGRESS_INTERVAL
        }
    }
}

// SAX can allocate an entire tag or comment before calling the handler.
// Bound markup before passing it to SAX while allowing streamed text and CDATA.
private class XmlMarkupLimit {
    private enum class Section { TEXT, TAG, COMMENT, INSTRUCTION, CDATA }

    private val prefix = ByteArray(9)
    private var section = Section.TEXT
    private var tokenSize = 0
    private var quote = 0
    private var previous = 0
    private var beforePrevious = 0

    fun accept(byte: Byte) {
        val value = byte.toInt()
        if (section == Section.TEXT) {
            if (value == '<'.code) {
                section = Section.TAG
                prefix[0] = byte
                tokenSize = 1
                quote = 0
                previous = 0
                beforePrevious = 0
            }
            return
        }
        if (section != Section.CDATA && ++tokenSize > MAX_MARKUP_BYTES) {
            throw LogError(R.string.error_log_xml_invalid)
        }
        when (section) {
            Section.TAG -> {
                acceptTag(byte, value)
                if (section == Section.COMMENT || section == Section.INSTRUCTION || section == Section.CDATA) {
                    previous = 0
                    beforePrevious = 0
                    return
                }
            }
            Section.COMMENT ->
                if (beforePrevious == '-'.code && previous == '-'.code && value == '>'.code) section = Section.TEXT
            Section.INSTRUCTION ->
                if (previous == '?'.code && value == '>'.code) section = Section.TEXT
            Section.CDATA ->
                if (beforePrevious == ']'.code && previous == ']'.code && value == '>'.code) section = Section.TEXT
            Section.TEXT -> Unit
        }
        beforePrevious = previous
        previous = value
    }

    private fun acceptTag(byte: Byte, value: Int) {
        if (tokenSize <= prefix.size) prefix[tokenSize - 1] = byte
        when {
            tokenSize == 2 && value == '?'.code -> section = Section.INSTRUCTION
            tokenSize == 4 && startsWith("<!--") -> section = Section.COMMENT
            tokenSize == 9 && startsWith("<![CDATA[") -> section = Section.CDATA
            tokenSize == 9 && startsWith("<!DOCTYPE") -> throw LogError(R.string.error_log_xml_invalid)
            quote != 0 -> if (value == quote) quote = 0
            value == '"'.code || value == '\''.code -> quote = value
            value == '>'.code -> section = Section.TEXT
        }
    }

    private fun startsWith(value: String): Boolean = value.indices.all { prefix[it].toInt() == value[it].code }
}

// Flush the character encoder at event boundaries without flushing the file per event.
private class XmlCache(private val output: OutputStream, private val directory: File) : OutputStream() {
    var bytes = 0L
        private set
    private var nextSpaceCheck = 0L

    override fun write(value: Int) {
        reserve(1)
        output.write(value)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        reserve(length)
        output.write(buffer, offset, length)
    }

    fun publish() = output.flush()

    private fun reserve(length: Int) {
        checkLog(bytes + length <= MAX_BYTES, R.string.error_log_size)
        if (bytes + length >= nextSpaceCheck) {
            checkSpace(directory)
            nextSpaceCheck = bytes + length + PROGRESS_INTERVAL
        }
        bytes += length
    }
}

private class Log4jHandler(
    private val context: CoroutineContext,
    private val cache: XmlCache,
    private val insert: (List<Event>) -> Unit
) : DefaultHandler() {
    private val writer = OutputStreamWriter(cache, Charsets.UTF_8)
    private val pending = ArrayList<Event>(512)
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        .withZone(ZoneId.systemDefault())
    private var nextId = 1L
    private var depth = 0
    private var eventDepth = 0
    private var textDepth = 0
    private var event: Event? = null
    private var firstBatch = true

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        context.ensureActive()
        depth++
        checkLog(depth <= 64, R.string.error_log_xml_invalid)
        if (event == null) {
            when {
                qName == ROOT && depth == 1 -> Unit
                qName == EVENT_SET && depth == 2 -> Unit
                qName == EVENT && depth in 2..3 -> startEvent(attributes)
                else -> throw LogError(R.string.error_log_xml_invalid)
            }
            return
        }
        checkLog(qName != EVENT, R.string.error_log_xml_invalid)
        if (depth == eventDepth + 1 && (qName == "log4j:message" || qName == "log4j:throwable")) {
            if (qName == "log4j:throwable") writer.write('\n'.code)
            textDepth = depth
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        context.ensureActive()
        if (textDepth != 0) writer.write(ch, start, length)
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        context.ensureActive()
        if (depth == textDepth) textDepth = 0
        if (depth == eventDepth) {
            writer.flush()
            val complete = checkNotNull(event)
            pending.add(complete.copy(length = cache.bytes - complete.offset))
            event = null
            eventDepth = 0
            if (pending.size >= if (firstBatch) 128 else 512) publish()
        }
        depth--
    }

    override fun error(exception: org.xml.sax.SAXParseException) = throw exception
    override fun fatalError(exception: org.xml.sax.SAXParseException) = throw exception

    fun publish() {
        if (pending.isEmpty()) return
        context.ensureActive()
        cache.publish()
        insert(pending.toList())
        pending.clear()
        firstBatch = false
    }

    private fun startEvent(attributes: Attributes) {
        checkLog(nextId <= MAX_EVENTS, R.string.error_entry_limit)
        val logger = attributes.getValue("logger").orEmpty()
        val level = attributes.getValue("level").orEmpty()
        val timestamp = attributes.getValue("timestamp").orEmpty()
        checkLog(logger.length <= 4096 && level.length <= 32 && timestamp.length <= 32,
            R.string.error_log_xml_invalid)
        val time = timestamp.toLongOrNull()?.let { timeFormat.format(Instant.ofEpochMilli(it)) } ?: timestamp
        val start = cache.bytes
        cache.write("$time $level $logger\n".toByteArray(Charsets.UTF_8))
        event = Event(nextId++, start, 0, cache.bytes, time, level, logger)
        eventDepth = depth
    }
}
