package org.logdroid.app

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class Utf8EventEncoderTest {
    @Test fun preservesLogicalOffsetsAndUnicodeAcrossWritesAndBufferBoundaries() {
        val out = ByteArrayOutputStream()
        val encoder = Utf8EventEncoder { buffer, count -> out.write(buffer, 0, count) }
        val prefix = "A".repeat(65534)
        val tail = "\uD83D\uDE00Ж漢"
        encoder.write(prefix)
        encoder.write(tail[0])
        assertEquals(65534L, encoder.bytes)
        encoder.write(tail.toCharArray(), 1, tail.length - 1)
        encoder.finishEvent()
        val expected = (prefix + tail).toByteArray(Charsets.UTF_8)
        assertEquals(expected.size.toLong(), encoder.bytes)
        assertTrue(out.size() < expected.size)
        encoder.publish()
        assertArrayEquals(expected, out.toByteArray())
    }
}
