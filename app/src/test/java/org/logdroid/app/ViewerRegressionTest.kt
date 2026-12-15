package org.logdroid.app

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CheckedInputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ViewerRegressionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun singleDiskSpanningMarkerStillAllowsZipEntryImport() = runBlocking {
        val xml = """<log4j:event logger="test.Logger" level="INFO" timestamp="0"><log4j:message>message</log4j:message></log4j:event>"""
            .toByteArray()
        val regular = ByteArrayOutputStream()
        ZipOutputStream(regular).use {
            it.putNextEntry(ZipEntry("sample.log4j"))
            it.write(xml)
        }
        val plainArchive = folder.newFile()
        plainArchive.writeBytes(regular.toByteArray())
        assertNull(validateZipCatalog(plainArchive))

        val marked = byteArrayOf(0x50, 0x4b, 0x07, 0x08) + regular.toByteArray()
        val fields = ByteBuffer.wrap(marked).order(ByteOrder.LITTLE_ENDIAN)
        val end = marked.size - 22
        val centralDirectory = fields.getInt(end + 16) + 4
        fields.putInt(end + 16, centralDirectory)
        fields.putInt(centralDirectory + 42, fields.getInt(centralDirectory + 42) + 4)
        val archive = folder.newFile()
        archive.writeBytes(marked)
        val entry = validateZipCatalog(archive)!!.single()
        val target = folder.newFile()
        val events = mutableListOf<Event>()
        CheckedInputStream(entry.open(archive), CRC32()).use { source ->
            assertEquals(entry.size, indexLog(source, target, { events.addAll(it) }, {}))
            assertEquals(entry.crc, source.checksum.value)
        }
        assertEquals("message", preview(target, events.single()).text)
        fields.putShort(end + 4, 1)
        archive.writeBytes(marked)
        assertThrows(LogError::class.java) { validateZipCatalog(archive) }
        Unit
    }

    @Test fun exclusionsWinAndClipboardUsesMessageBytesInFileOrder() = runBlocking {
        val target = folder.newFile()
        val firstMessage = "before\nstack"
        val cached = "header\n$firstMessage" + "header\nafter"
        target.writeText(cached)
        val boundary = "header\n$firstMessage".length.toLong()
        val first = Event(0, 0, boundary, 7, "time1", "ERROR", "test.Logger")
        val second = Event(1, boundary, 12, boundary + 7, "time2", "INFO", "test.Other")
        val filters = Filters(levels = setOf("ERROR", "INFO"), excludedLevels = setOf("ERROR"))
        RandomAccessFile(target, "r").use { input ->
            assertNull(inspect(input, first, filters, "before"))
            assertEquals(1L, inspect(input, second, filters, "after"))
            assertNull(inspect(input, second, filters.copy(included = setOf(second.logger),
                excluded = setOf(second.logger)), "after"))
            assertEquals("time1: before\nstack\ntime2: after", clipboardText(input, listOf(second, first)))
        }
        target.writeText("a".repeat(CLIPBOARD_CHAR_LIMIT + 1))
        RandomAccessFile(target, "r").use { input ->
            assertNull(clipboardText(input, listOf(first.copy(length = target.length(), messageOffset = 0))))
        }
    }
}
