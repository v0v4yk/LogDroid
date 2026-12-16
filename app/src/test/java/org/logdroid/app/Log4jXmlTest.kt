package org.logdroid.app

import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Log4jXmlTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun fragmentsExposeDecodedMessagesAndStacksThroughTheExistingIndex() = runBlocking {
        val xml = event("first &amp; second\n<![CDATA[<log4j:event>]]>", "trace &lt;frame&gt;") +
            event("é 😀", logger = "Other")
        val source = xml.toByteArray()
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        val timing = XmlImportTiming()
        val read = indexLog(object : ByteArrayInputStream(source) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(length, 7))
        }, file, { events.addAll(it) }, {}, timing)
        assertEquals(source.size.toLong(), read)
        assertTrue(timing.parseAndPublishNanos > 0)
        assertTrue(timing.inputNanos > 0)
        assertTrue(timing.handlerNanos > 0)
        assertTrue(timing.cacheWriteNanos > 0)
        assertEquals(2, events.size)
        assertEquals("Demo", events[0].logger)
        assertEquals("ERROR", events[0].level)
        assertEquals("first & second\n<log4j:event>\ntrace <frame>", preview(file, events[0]).text)
        assertEquals("é 😀", preview(file, events[1]).text)
        RandomAccessFile(file, "r").use { input ->
            assertEquals(1L, inspect(input, events[0], Filters(contains = "<frame>"), "first & second"))
            assertEquals(0L, inspect(input, events[0], Filters(), "log4j:message"))
        }
    }

    @Test fun wrappedXmlWithDeclarationFindsTextBeyondThePreviewLimit() = runBlocking {
        val xml = "\uFEFF<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!--> <!DOCTYPE example> --><?logdroid test?>" +
            "<log4j:eventSet xmlns:log4j=\"http://jakarta.apache.org/log4j/\">" +
            event("x".repeat(150_000) + "unique tail") + "</log4j:eventSet>"
        val file = folder.newFile()
        val events = mutableListOf<Event>()
        indexLog(xml.byteInputStream(), file, { events.addAll(it) }, {})
        val row = events.single()
        assertTrue(preview(file, row).truncated)
        RandomAccessFile(file, "r").use { input ->
            assertEquals(1L, inspect(input, row, Filters(), "unique tail"))
            val match = matchWindow(input, row, "unique tail", 1)
            assertEquals("unique tail", match.text.substring(checkNotNull(match.active)))
        }
    }

    @Test fun rejectsIncompleteEventsAndDoctypeInsideTheLog() {
        val file = folder.newFile()
        for (xml in listOf(
            "<log4j:event logger=\"Demo\"><log4j:message>unfinished",
            event("valid") + "<!DOCTYPE log4j:event SYSTEM \"file:///never-read\">"
        )) {
            val inserted = mutableListOf<Event>()
            val error = assertThrows(LogError::class.java) {
                runBlocking { indexLog(xml.byteInputStream(), file, { inserted.addAll(it) }, {}) }
            }
            assertEquals(R.string.error_log_xml_invalid, error.resource)
            assertTrue(inserted.isEmpty())
        }
    }

    @Test fun cancellationStopsPublicationAfterTheFirstBatch() {
        val file = folder.newFile()
        var records = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                indexLog(event("example").repeat(800).byteInputStream(), file, { batch ->
                    records += batch.size
                    assertEquals(batch.last().offset + batch.last().length, file.length())
                    throw CancellationException("Test cancellation")
                }, {})
            }
        }
        assertEquals(128, records)
    }

    @Test fun capsMarkupBeforeSaxMaterializesLargeAttributes() {
        val file = folder.newFile()
        val xml = event("valid", logger = ">".repeat(256 * 1024))
        val error = assertThrows(LogError::class.java) {
            runBlocking { indexLog(xml.byteInputStream(), file, { fail("Unexpected event") }, {}) }
        }
        assertEquals(R.string.error_log_xml_invalid, error.resource)
    }

    @Test fun recognizesLog4jFilesInsideZipRegardlessOfCase() {
        assertTrue(isLogArchiveEntry("folder/station.LOG4J"))
        assertTrue(isLogArchiveEntry("folder/station.log"))
        assertFalse(isLogArchiveEntry("folder/station.log4j.bak"))
    }

    private fun event(message: String, stack: String? = null, logger: String = "Demo"): String =
        """<log4j:event logger="$logger" level="ERROR" timestamp="1797063810585"><log4j:message>$message</log4j:message>""" +
            (stack?.let { "<log4j:throwable>$it</log4j:throwable>" } ?: "") +
            "</log4j:event>\n"
}
