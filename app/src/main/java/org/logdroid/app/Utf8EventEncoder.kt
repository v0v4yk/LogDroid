package org.logdroid.app

internal class Utf8EventEncoder(private val sink: (ByteArray, Int) -> Unit) {
    private val buffer = ByteArray(64 * 1024)
    private var used = 0
    private var drained = 0L
    private var highSurrogate: Char? = null
    val bytes get() = drained + used

    fun write(text: String) {
        for (index in text.indices) write(text[index])
    }

    fun write(text: CharArray, start: Int, length: Int) {
        for (index in start until start + length) write(text[index])
    }

    fun write(char: Char) {
        val high = highSurrogate
        if (high == null && char.code < 0x80) {
            if (used == buffer.size) publish()
            byte(char.code)
            return
        }
        // A SAX character callback may end between the two halves of a supplementary character.
        if (high != null) {
            highSurrogate = null
            if (char.isLowSurrogate()) {
                encode(Character.toCodePoint(high, char))
                return
            }
            encode('?'.code)
        }
        when {
            char.isHighSurrogate() -> highSurrogate = char
            char.isLowSurrogate() -> encode('?'.code)
            else -> encode(char.code)
        }
    }

    fun finishEvent() {
        if (highSurrogate != null) {
            highSurrogate = null
            encode('?'.code)
        }
    }

    fun publish() {
        if (used == 0) return
        sink(buffer, used)
        drained += used
        used = 0
    }

    private fun encode(code: Int) {
        if (used > buffer.size - 4) publish()
        when {
            code < 0x80 -> byte(code)
            code < 0x800 -> {
                byte(0xc0 or (code shr 6))
                continuation(code)
            }
            code < 0x10000 -> {
                byte(0xe0 or (code shr 12))
                continuation(code shr 6)
                continuation(code)
            }
            else -> {
                byte(0xf0 or (code shr 18))
                continuation(code shr 12)
                continuation(code shr 6)
                continuation(code)
            }
        }
    }

    private fun byte(value: Int) {
        buffer[used++] = value.toByte()
    }

    private fun continuation(value: Int) = byte(0x80 or (value and 0x3f))
}
