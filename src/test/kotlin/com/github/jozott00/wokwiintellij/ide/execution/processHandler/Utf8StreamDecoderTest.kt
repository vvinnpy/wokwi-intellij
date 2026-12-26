package com.github.jozott00.wokwiintellij.ide.execution.processHandler

import kotlin.test.Test
import kotlin.test.assertEquals

class Utf8StreamDecoderTest {

    @Test
    fun `decodes split three-byte character across packets`() {
        val bytes = "你好".toByteArray(Charsets.UTF_8)
        val decoder = Utf8StreamDecoder()

        val out = bytes.indices.joinToString("") { index ->
            decoder.decode(byteArrayOf(bytes[index]))
        }

        assertEquals("你好", out)
    }

    @Test
    fun `decodes split four-byte character across packets`() {
        val bytes = "😄".toByteArray(Charsets.UTF_8)
        val decoder = Utf8StreamDecoder()

        val out = bytes.indices.map { index -> decoder.decode(byteArrayOf(bytes[index])) }

        assertEquals("😄", out.joinToString(""))
    }

    @Test
    fun `keeps ascii output immediate`() {
        val decoder = Utf8StreamDecoder()
        assertEquals(">>> ", decoder.decode(">>> ".toByteArray(Charsets.UTF_8)))
        assertEquals("", decoder.decode(ByteArray(0)))
    }
}
