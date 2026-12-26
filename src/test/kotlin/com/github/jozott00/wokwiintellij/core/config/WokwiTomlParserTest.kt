package com.github.jozott00.wokwiintellij.core.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class WokwiTomlParserTest {

    @Test
    fun `parses wokwi table and ignores unknown names`() {
        val result = assertIs<WokwiTomlParseResult.Success>(
            WokwiTomlParser.parse(
                """
                [wokwi]
                version = 1
                elf = "build/firmware.elf"
                firmware = "build/firmware.bin"
                gdbServerPort = 3333
                rfc2217ServerPort = 4000
                vcdFile = "trace.vcd"
                unexpected = "ignored"
                """.trimIndent()
            )
        )

        assertEquals(1, result.config.wokwi.version)
        assertEquals("build/firmware.elf", result.config.wokwi.elf)
        assertEquals("build/firmware.bin", result.config.wokwi.firmware)
        assertEquals(3333, result.config.wokwi.gdbServerPort)
        assertEquals(4000, result.config.wokwi.rfc2217ServerPort)
        assertEquals("trace.vcd", result.config.wokwi.vcdFile)
    }

    @Test
    fun `parses config without optional elf`() {
        val result = assertIs<WokwiTomlParseResult.Success>(
            WokwiTomlParser.parse(
                """
                [wokwi]
                version = 1
                firmware = "ESP32_GENERIC.bin"
                rfc2217ServerPort = 4000
                """.trimIndent()
            )
        )

        assertEquals(null, result.config.wokwi.elf)
        assertEquals("ESP32_GENERIC.bin", result.config.wokwi.firmware)
        assertEquals(4000, result.config.wokwi.rfc2217ServerPort)
    }

    @Test
    fun `parses custom chip tables`() {
        val result = assertIs<WokwiTomlParseResult.Success>(
            WokwiTomlParser.parse(
                """
                [wokwi]
                version = 1
                elf = "build/firmware.elf"
                firmware = "build/firmware.bin"

                [[chip]]
                name = "my-chip"
                binary = "chips/my-chip.wasm"
                """.trimIndent()
            )
        )

        assertEquals(1, result.config.chip.size)
        assertEquals("my-chip", result.config.chip.single().name)
        assertEquals("chips/my-chip.wasm", result.config.chip.single().binary)
    }

    @Test
    fun `returns failure for malformed toml`() {
        assertIs<WokwiTomlParseResult.Failure>(
            WokwiTomlParser.parse(
                """
                [wokwi]
                version =
                """.trimIndent()
            )
        )
    }

    @Test
    fun `returns failure when wokwi table is missing`() {
        assertIs<WokwiTomlParseResult.Failure>(
            WokwiTomlParser.parse(
                """
                [other]
                version = 1
                """.trimIndent()
            )
        )
    }

    @Test
    fun `returns failure when required wokwi field is missing`() {
        assertIs<WokwiTomlParseResult.Failure>(
            WokwiTomlParser.parse(
                """
                [wokwi]
                version = 1
                elf = "build/firmware.elf"
                """.trimIndent()
            )
        )
    }
}
