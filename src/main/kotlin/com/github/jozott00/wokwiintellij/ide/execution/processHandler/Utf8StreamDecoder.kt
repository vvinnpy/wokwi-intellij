package com.github.jozott00.wokwiintellij.ide.execution.processHandler

/**
 * Incremental UTF-8 decoder for UART byte chunks.
 *
 * Wokwi's `uartData` messages are arbitrary byte slices, so a multi-byte character
 * (e.g. Chinese text in the MicroPython REPL) can be split across two packets.
 * Decoding each packet independently would replace the split character with U+FFFD.
 * This decoder keeps the incomplete trailing sequence until the next packet arrives.
 */
class Utf8StreamDecoder {
    private var tail = ByteArray(0)

    fun decode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""

        val all = tail + bytes
        // Scan backwards from the end for a leading byte whose UTF-8 sequence is incomplete.
        var cut = all.size
        for (tailLength in 1..minOf(4, all.size)) {
            val start = all.size - tailLength
            val first = all[start].toInt() and 0xFF
            val expectedLength = when {
                first >= 0xF0 -> 4
                first >= 0xE0 -> 3
                first >= 0xC0 -> 2
                else -> 1
            }
            if (expectedLength > tailLength) {
                cut = start
                break
            }
        }

        tail = all.copyOfRange(cut, all.size)
        return if (cut > 0) String(all, 0, cut, Charsets.UTF_8) else ""
    }
}
