package org.logdroid.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val END_SIGNATURE = 0x06054b50
private const val ZIP64_END_SIGNATURE = 0x06064b50
private const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50
private const val ENTRY_SIGNATURE = 0x02014b50
private const val MAX_ENTRIES = 20_000
private const val MAX_DIRECTORY_BYTES = 16L * 1024 * 1024

internal fun isLogArchiveEntry(name: String): Boolean =
    name.endsWith(".log", true) || name.endsWith(".txt", true) || name.endsWith(".log4j", true)

internal fun validateZipCatalog(file: File) = RandomAccessFile(file, "r").use { input ->
    val size = input.length()
    checkLog(size >= 22, R.string.error_zip_invalid)
    val tailSize = minOf(size, 65_557).toInt()
    val tail = readAt(input, size - tailSize, tailSize)
    val end = (tailSize - 22 downTo 0).firstOrNull { offset ->
        tail.getInt(offset) == END_SIGNATURE && offset + 22 + tail.u16(offset + 20) == tailSize
    } ?: throw LogError(R.string.error_zip_invalid)
    checkLog(tail.u16(end + 4) == 0 && tail.u16(end + 6) == 0, R.string.error_zip_split)
    val count = tail.u16(end + 10)
    val directoryBytes = tail.u32(end + 12)
    val directoryStart = tail.u32(end + 16)
    val endOffset = size - tailSize + end
    val catalog = if (count == 0xffff || directoryBytes == 0xffffffffL || directoryStart == 0xffffffffL) {
        val locator = readAt(input, endOffset - 20, 20)
        checkLog(locator.getInt(0) == ZIP64_LOCATOR_SIGNATURE && locator.getInt(4) == 0 && locator.getInt(16) == 1,
            R.string.error_zip64_invalid)
        val recordOffset = locator.getLong(8)
        val record = readAt(input, recordOffset, 56)
        checkLog(record.getInt(0) == ZIP64_END_SIGNATURE && record.getInt(16) == 0 && record.getInt(20) == 0,
            R.string.error_zip64_invalid)
        Catalog(record.getLong(32), record.getLong(40), record.getLong(48), recordOffset)
    } else {
        Catalog(count.toLong(), directoryBytes, directoryStart, endOffset)
    }
    checkLog(catalog.count in 0..MAX_ENTRIES.toLong() && catalog.length in 0..MAX_DIRECTORY_BYTES,
        R.string.error_zip_catalog_limit)
    checkLog(catalog.start >= 0 && catalog.start == catalog.end - catalog.length, R.string.error_zip_catalog_invalid)
    val directory = readAt(input, catalog.start, catalog.length.toInt())
    var offset = 0
    repeat(catalog.count.toInt()) {
        checkLog(offset <= directory.limit() - 46 && directory.getInt(offset) == ENTRY_SIGNATURE,
            R.string.error_zip_catalog_invalid)
        offset += 46 + directory.u16(offset + 28) + directory.u16(offset + 30) + directory.u16(offset + 32)
    }
    checkLog(offset == directory.limit(), R.string.error_zip_catalog_invalid)
}

private data class Catalog(val count: Long, val length: Long, val start: Long, val end: Long)

private fun readAt(file: RandomAccessFile, offset: Long, count: Int): ByteBuffer {
    checkLog(offset in 0..(file.length() - count), R.string.error_zip_invalid)
    val bytes = ByteArray(count)
    file.seek(offset)
    file.readFully(bytes)
    return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
}

private fun ByteBuffer.u16(index: Int) = getShort(index).toInt() and 0xffff
private fun ByteBuffer.u32(index: Int) = getInt(index).toLong() and 0xffffffffL

