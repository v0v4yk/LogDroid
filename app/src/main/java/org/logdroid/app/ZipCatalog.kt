package org.logdroid.app

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

private const val END_SIGNATURE = 0x06054b50
private const val ZIP64_END_SIGNATURE = 0x06064b50
private const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50
private const val ENTRY_SIGNATURE = 0x02014b50
private const val SPANNED_SIGNATURE = 0x08074b50
private const val LOCAL_HEADER_SIGNATURE = 0x04034b50
private const val MAX_ENTRIES = 20_000
private const val MAX_DIRECTORY_BYTES = 16L * 1024 * 1024

internal fun isLogArchiveEntry(name: String): Boolean =
    name.endsWith(".log", true) || name.endsWith(".txt", true) || name.endsWith(".log4j", true)

internal data class MarkedZipEntry(
    val name: String, val size: Long, val crc: Long, val offset: Long, val end: Long, val method: Int
) {
    fun open(file: File): InputStream {
        val source = file.inputStream()
        val bounded = object : InputStream() {
            private var remaining = end - offset
            override fun read(): Int {
                if (remaining == 0L) return -1
                return source.read().also { if (it >= 0) remaining-- }
            }
            override fun read(bytes: ByteArray, start: Int, length: Int): Int {
                if (length == 0) return 0
                if (remaining == 0L) return -1
                return source.read(bytes, start, minOf(remaining, length.toLong()).toInt())
                    .also { if (it > 0) remaining -= it }
            }
            override fun close() = source.close()
        }
        val zip = ZipInputStream(bounded.buffered(64 * 1024))
        try {
            source.channel.position(offset)
            val entry = zip.nextEntry
            checkLog(entry?.name == name && entry.method == method, R.string.error_zip_invalid)
            return zip
        } catch (error: Exception) {
            zip.close()
            throw error
        }
    }
}

// Some single-disk writers emit the spanning marker ahead of the first local
// header. Read those members explicitly; Android's ZipFile can reject the marker.
internal fun validateZipCatalog(file: File): List<MarkedZipEntry>? = RandomAccessFile(file, "r").use { input ->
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
    val prefix = readAt(input, 0, 8)
    val marked = prefix.getInt(0) == SPANNED_SIGNATURE && prefix.getInt(4) == LOCAL_HEADER_SIGNATURE
    if (marked) checkLog(tail.u16(end + 8) == count, R.string.error_zip_split)
    val members = if (marked) mutableListOf<MarkedZipEntry>() else null
    var offset = 0
    repeat(catalog.count.toInt()) {
        checkLog(offset <= directory.limit() - 46 && directory.getInt(offset) == ENTRY_SIGNATURE,
            R.string.error_zip_catalog_invalid)
        val nameLength = directory.u16(offset + 28)
        val endOfEntry = offset + 46 + nameLength + directory.u16(offset + 30) + directory.u16(offset + 32)
        checkLog(endOfEntry <= directory.limit(), R.string.error_zip_catalog_invalid)
        if (members != null) {
            checkLog(directory.u16(offset + 34) == 0, R.string.error_zip_split)
            val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(
                directory.array(), offset + 46, nameLength
            )).toString()
            if (isLogArchiveEntry(name)) {
                val local = directory.u32(offset + 42)
                val uncompressed = directory.u32(offset + 24)
                checkLog(local in 4..(catalog.start - 30) && uncompressed != 0xffffffffL,
                    R.string.error_zip_catalog_invalid)
                members += MarkedZipEntry(name, uncompressed, directory.u32(offset + 16), local,
                    catalog.start, directory.u16(offset + 10))
            }
        }
        offset = endOfEntry
    }
    checkLog(offset == directory.limit(), R.string.error_zip_catalog_invalid)
    members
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

