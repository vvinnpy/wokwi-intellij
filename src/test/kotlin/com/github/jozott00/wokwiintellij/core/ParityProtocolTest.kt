package com.github.jozott00.wokwiintellij.core

import com.github.jozott00.wokwiintellij.TestProjectFiles
import com.github.jozott00.wokwiintellij.core.config.SdCardSource
import com.github.jozott00.wokwiintellij.core.config.WokwiConfigResolveResult
import com.github.jozott00.wokwiintellij.core.config.WokwiConfigResolver
import com.github.jozott00.wokwiintellij.core.config.WokwiTomlParseResult
import com.github.jozott00.wokwiintellij.core.config.WokwiTomlParser
import com.github.jozott00.wokwiintellij.core.firmware.EspIdfFirmwarePackager
import com.github.jozott00.wokwiintellij.core.firmware.FirmwarePackResult
import com.github.jozott00.wokwiintellij.core.protocol.InboundDecodeResult
import com.github.jozott00.wokwiintellij.core.protocol.InboundMessage
import com.github.jozott00.wokwiintellij.core.protocol.OutboundMessage
import com.github.jozott00.wokwiintellij.core.protocol.ProtocolCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParityProtocolTest {

    @Test
    fun `parses and resolves multi-board sdcard and net configuration`() {
        val content = """
            [wokwi]
            version = 1

            [[mcu]]
            part = "esp"
            firmware = "main.bin"
            rfc2217ServerPort = 4000

            [[mcu]]
            part = "esp2"
            firmware = "other.bin"
            rfc2217ServerPort = 4001

            [[sdcard]]
            part = "esp"
            folder = "sdcard"
            size = "8M"
            writeback = true

            [net]
            gateway = "ws://localhost:9011"

            [[net.forward]]
            local = "8080:target"
            remote = "10.13.37.2:80"
        """.trimIndent()

        val parsed = assertIs<WokwiTomlParseResult.Success>(WokwiTomlParser.parse(content)).config
        assertEquals(2, parsed.mcu.size)
        assertEquals(1, parsed.sdcard.size)
        assertEquals("ws://localhost:9011", parsed.net?.gateway)

        val files = TestProjectFiles()
        val configFile = files.addFile("wokwi.toml")
        val diagramFile = files.addFile("diagram.json")
        files.addFile("main.bin")
        files.addFile("other.bin")
        files.addFile("sdcard/test.txt")

        val resolved = assertIs<WokwiConfigResolveResult.Success>(
            WokwiConfigResolver.resolve(configFile, diagramFile, parsed, files)
        ).config
        assertEquals(2, resolved.effectiveBoards.size)
        assertEquals("esp", resolved.effectiveBoards[0].part)
        assertEquals(4001, resolved.effectiveBoards[1].rfc2217ServerPort)
        assertEquals(1, resolved.sdCards.size)
        assertEquals(SdCardSource.FOLDER, resolved.sdCards[0].source)
        assertEquals(8L * 1024 * 1024, resolved.sdCards[0].sizeBytes)
        assertTrue(resolved.sdCards[0].writeback)
        assertEquals(listOf("8080:target" to "10.13.37.2:80"), resolved.netForwards)
    }

    @Test
    fun `parses size suffixes`() {
        assertEquals(512L * 1024, WokwiConfigResolver.parseSize("512K"))
        assertEquals(8L * 1024 * 1024, WokwiConfigResolver.parseSize("8M"))
        assertEquals(1024L, WokwiConfigResolver.parseSize("1kb"))
        assertNull(WokwiConfigResolver.parseSize("bad"))
    }

    @Test
    fun `encodes segmented ESP-IDF firmware as a firmware array`() {
        val encoded = ProtocolCodec.encode(
            OutboundMessage.SimulatorStart(
                diagram = "{}",
                license = "key",
                firmware = "",
                firmwareFormat = "bin",
                flashSections = listOf(
                    OutboundMessage.FlashSection(0x1000, "AQID"),
                    OutboundMessage.FlashSection(0x8000, "BAUG"),
                ),
                flashSize = "8MB",
                mcus = listOf(OutboundMessage.McuPayload("esp", "", flashSize = "8MB")),
                sdcards = listOf(
                    OutboundMessage.SdCardPayload(
                        part = "esp",
                        sizeBytes = 8 * 1024 * 1024,
                        files = listOf(OutboundMessage.SdCardFilePayload("a.txt", "aGVsbG8=")),
                        export = "files",
                    )
                ),
                waitForDebuggers = listOf("esp"),
            )
        )
        val payload = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(2, payload["firmware"]!!.jsonArray.size)
        assertEquals(0x1000, payload["firmware"]!!.jsonArray[0].jsonObject["offset"]!!.jsonPrimitive.content.toInt())
        assertEquals("AQID", payload["firmware"]!!.jsonArray[0].jsonObject["data"]!!.jsonPrimitive.content)
        assertEquals("8MB", payload["flashSize"]!!.jsonPrimitive.content)
        assertEquals("esp", payload["mcus"]!!.jsonArray[0].jsonObject["part"]!!.jsonPrimitive.content)
        assertEquals("files", payload["sdcards"]!!.jsonArray[0].jsonObject["export"]!!.jsonPrimitive.content)
        assertEquals("esp", payload["waitForDebuggers"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun `decodes WiFi gateway and diagram editor messages`() {
        val connect = assertIs<InboundDecodeResult.Decoded>(
            ProtocolCodec.decode("""{"command":"wifiConnect","params":"wss://netwi.wokwi.com/"}""")
        ).message
        assertEquals("wss://netwi.wokwi.com/", assertIs<InboundMessage.WifiConnect>(connect).params)

        val frame = assertIs<InboundDecodeResult.Decoded>(
            ProtocolCodec.decode("""{"command":"wifiFrame","frame":[1,2,255]}""")
        ).message
        assertEquals(3, assertIs<InboundMessage.WifiFrame>(frame).frame!!.jsonArray.size)

        assertIs<InboundMessage.WifiError>(
            assertIs<InboundDecodeResult.Decoded>(
                ProtocolCodec.decode("""{"command":"wifiError","error":"disconnected"}""")
            ).message
        )

        val export = assertIs<InboundMessage.SdCardExport>(
            assertIs<InboundDecodeResult.Decoded>(
                ProtocolCodec.decode("""{"command":"sdcard:export","part":"esp","files":[{"name":"a.txt","content":"aGVsbG8="}]}""")
            ).message
        )
        val exportedFiles = export.files!!
        assertEquals("a.txt", exportedFiles.first().name)
        assertEquals("aGVsbG8=", exportedFiles.first().content)

        val change = assertIs<InboundMessage.DiagramChange>(
            assertIs<InboundDecodeResult.Decoded>(
                ProtocolCodec.decode("""{"command":"diagramChange","diagram":"{}"}""")
            ).message
        )
        assertEquals("{}", change.diagram)

        val url = assertIs<InboundMessage.OpenWokwiUrl>(
            assertIs<InboundDecodeResult.Decoded>(
                ProtocolCodec.decode("""{"command":"openWokwiUrl","path":"/vscode/getting-started","subdomain":"docs"}""")
            ).message
        )
        assertEquals("docs", url.subdomain)
    }

    @Test
    fun `packager preserves ESP-IDF flash sections and flash size`() {
        val files = TestProjectFiles()
        val flasherArgs = files.addFile(
            "flasher_args.json",
            """
            {
              "flash_files": { "0x1000": "bootloader.bin", "0x10000": "app.bin" },
              "flash_settings": { "flash_size": "8MB" }
            }
            """.trimIndent()
        )
        files.addFile("bootloader.bin", byteArrayOf(1, 2, 3))
        files.addFile("app.bin", byteArrayOf(4, 5))

        val result = assertIs<FirmwarePackResult.Success>(EspIdfFirmwarePackager.pack(flasherArgs, files))
        assertEquals(2, result.sections.size)
        assertEquals(0x1000, result.sections[0].offset)
        assertEquals("8MB", result.flashSize)

        val encoded = ProtocolCodec.encode(
            OutboundMessage.SimulatorStart(
                diagram = "{}", license = "key", firmware = "", firmwareFormat = "bin",
                flashSections = result.sections.map { OutboundMessage.FlashSection(it.offset, "AQID") },
            )
        )
        val array = Json.parseToJsonElement(encoded).jsonObject["firmware"]!!.jsonArray
        assertEquals(0x1000, array[0].jsonObject["offset"]!!.jsonPrimitive.content.toInt())
        assertEquals(0x10000, array[1].jsonObject["offset"]!!.jsonPrimitive.content.toInt())
    }
}
