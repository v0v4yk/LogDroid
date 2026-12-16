package org.logdroid.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

class ParsingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun recognizesBothLayouts() {
        val message = "Ошибка"
        for (prefix in listOf(
            "2026-01-01 10:11:12,000 [main] ERROR com.example.Worker - ",
            "ERROR 2026-01-01 10:11:12.000 com.example.Worker - "
        )) {
            val text = prefix + message
            val header = checkNotNull(PatternLayoutParser.parse(text))
            assertEquals("ERROR", header.level)
            assertEquals("com.example.Worker", header.logger)
            assertEquals(message, text.substring(header.messageIndex))
        }
        assertNull(PatternLayoutParser.parse("  at com.example.Worker.run(Worker.java:3)"))
    }

    @Test fun matcherHandlesOverlapAndCaseAcrossChunks() {
        val matcher = Substring("aAbВ")
        "aaa".forEach(matcher::accept)
        assertFalse(matcher.found)
        "Bв".forEach(matcher::accept)
        assertTrue(matcher.found)
    }

    @Test fun loggerExclusionWins() {
        val event = Event(1, 0, 100, 25, "", "WARN", "example.Worker")
        val filters = Filters(levels = setOf("WARN", "ERROR"), included = setOf(event.logger))
        assertTrue(filters.accepts(event))
        assertFalse(filters.copy(excluded = setOf(event.logger)).accepts(event))
        assertFalse(filters.copy(levels = setOf("INFO")).accepts(event))
    }

    @Test fun stackIsIndexedWithEventAndSearchFindsEveryOccurrence() = runBlocking {
        val source = "2026-01-01 10:11:12,000 ERROR example.Worker - Ошибка boom\r\n" +
            "    at example.test(Worker.java:3) BOOM\r\n" +
            "2026-01-01 10:11:13,000 INFO example.Worker - completed\r\n"
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        val length = indexLog(source.byteInputStream(), file, { events.addAll(it) }, {})
        assertEquals(source.toByteArray().size.toLong(), length)
        assertEquals(listOf("ERROR", "INFO"), events.map { it.level })
        assertTrue(preview(file, events[0]).text.contains("at example.test"))
        assertTrue(preview(file, events[0], maxBytes = 4).truncated)
        RandomAccessFile(file, "r").use { input ->
            assertEquals(2L, inspect(input, events[0], Filters(contains = "worker.java"), "boom"))
            assertNull(inspect(input, events[0], Filters(messageExclusions = mapOf("worker.java" to true)), "boom"))
            val result = matchWindow(input, events[0], "boom", 2)
            assertEquals("BOOM", result.text.substring(checkNotNull(result.active)))
        }
    }

    @Test fun appliesMultipleMessageExclusionsAndCountsSearchAcrossCrLfEvents() = runBlocking {
        val source = "2026-01-01 10:11:12,000 INFO example.Worker - first\r\n" +
            "DispenseHere: [1]\r\n" +
            "2026-01-01 10:11:13,000 INFO example.Worker - second\r\n" +
            "DISPENSEHERE: [2]\r\n" +
            "2026-01-01 10:11:14,000 INFO example.Worker - kept\r\n" +
            "worker - kept\r\n"
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        indexLog(source.byteInputStream(), file, { events.addAll(it) }, {})
        val exclusions = mapOf("DispenseHere: [1]" to true, "DispenseHere: [2]" to true, "INFO" to true)
        val filters = Filters(contains = "\r\n", messageExclusions = exclusions)

        RandomAccessFile(file, "r").use { input ->
            val matcher = EventTextMatcher(filters, "worker - kept")
            assertNull(matcher.inspect(input, events[0]))
            assertNull(matcher.inspect(input, events[1]))
            assertEquals(2L, matcher.inspect(input, events[2]))
            val disabled = filters.copy(messageExclusions = exclusions + ("DispenseHere: [2]" to false))
            assertEquals(1L, inspect(input, events[1], disabled, "worker"))
            val removed = filters.copy(messageExclusions = exclusions - "DispenseHere: [1]")
            assertEquals(1L, inspect(input, events[0], removed, "worker"))
        }
    }

    @Test fun malformedHeaderKeepsWholeEventAvailableToPreviewSearchAndCopy() = runBlocking {
        val source = "2026-01-01 10:11:12,000 INFO example.".toByteArray() + byteArrayOf(0xFF.toByte()) +
            " - Xé KEEP\r\n".toByteArray()
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        indexLog(source.inputStream(), file, { events.addAll(it) }, {})
        val event = events.single()

        assertEquals(event.offset, event.messageOffset)
        assertTrue(preview(file, event).text.endsWith("Xé KEEP"))
        RandomAccessFile(file, "r").use { input ->
            assertEquals(1L, inspect(input, event, Filters(contains = "KEEP"), "é"))
            assertEquals(source.toString(Charsets.UTF_8).trimEnd(), clipboardText(input, events)!!.trimEnd())
        }
    }

    @Test fun malformedHeaderWithEmptyMessageStaysWithinEvent() = runBlocking {
        val source = "2026-01-01 10:11:12,000 INFO example.".toByteArray() + byteArrayOf(0xFF.toByte()) +
            " - \n".toByteArray()
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        indexLog(source.inputStream(), file, { events.addAll(it) }, {})
        val event = events.single()

        assertEquals("INFO", event.level)
        assertEquals(event.offset, event.messageOffset)
        assertTrue(preview(file, event).text.contains("example.\uFFFD"))
        RandomAccessFile(file, "r").use { input ->
            assertEquals(1L, inspect(input, event, Filters(), "example"))
            assertEquals(source.toString(Charsets.UTF_8).trimEnd(), clipboardText(input, events)!!.trimEnd())
        }
    }

    @Test fun bomPreservesStructuredRowsAndExactMessageOffset() = runBlocking {
        val prefix = "\uFEFF2026-01-01 10:11:12,000 ERROR example.Ж - "
        val source = prefix + "Ошибка\n    at example.Worker.run()\n" +
            "2026-01-01 10:11:13,000 INFO example.Worker - Ready\n"
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        indexLog(source.byteInputStream(), file, { events.addAll(it) }, {})

        assertEquals(listOf("ERROR", "INFO"), events.map(Event::level))
        assertEquals("example.Ж", events.first().logger)
        assertEquals(prefix.toByteArray().size.toLong(), events.first().messageOffset)
        assertEquals("Ошибка\n    at example.Worker.run()", preview(file, events.first()).text)
        assertEquals("Ready", preview(file, events.last()).text)
    }

    @Test fun validatesZipDirectoryAndRejectsTruncation() {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("example.log"))
            it.write("example".toByteArray())
            it.closeEntry()
        }
        validateZipCatalog(file)
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 3) }
        assertThrows(IllegalStateException::class.java) { validateZipCatalog(file) }
    }
}

