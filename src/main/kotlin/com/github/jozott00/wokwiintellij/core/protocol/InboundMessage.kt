package com.github.jozott00.wokwiintellij.core.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Inbound message sent by the embedded Wokwi iframe to the IntelliJ backend.
 *
 * Unknown commands are represented by [Unknown] so the simulator can log or forward them without losing
 * the raw payload. Known commands should model only fields that are part of the stable protocol contract.
 */
sealed interface InboundMessage {
    val command: String

    /** Wire-level command names sent by Wokwi's VS Code-compatible simulator endpoint. */
    object Command {
        const val START = "start"
        const val SWITCH_TO_BASE64 = "switchToBase64"
        const val LOAD_RESOURCE = "loadResource"
        const val UART_DATA = "uartData"
        const val CHIP_OUTPUT = "chipOutput"
        const val WIFI_CONNECT = "wifiConnect"
        const val WIFI_FRAME = "wifiFrame"
        const val WIFI_ERROR = "wifiError"
        const val GDB_RESPONSE = "gdbResponse"
        const val SIM_RUN = "sim:run"
        const val SIM_PAUSE = "sim:pause"
        const val SIM_STOP = "sim:stop"
        const val VCD_READY = "vcd:ready"
        const val VCD_ERROR = "vcd:error"
        const val SDCARD_EXPORT = "sdcard:export"
        const val DIAGRAM_CHANGE = "diagramChange"
        const val DIAGRAM_EDIT_AS_TEXT = "diagramEditAsText"
        const val OPEN_WOKWI_URL = "openWokwiUrl"
    }

    @Serializable
    data class Ready(
        override val command: String = Command.START,
    ) : InboundMessage

    @Serializable
    data class SwitchToBase64(
        override val command: String = Command.SWITCH_TO_BASE64,
    ) : InboundMessage

    @Serializable
    data class SimulationRunning(override val command: String = Command.SIM_RUN) : InboundMessage

    @Serializable
    data class SimulationPaused(override val command: String = Command.SIM_PAUSE) : InboundMessage

    @Serializable
    data class SimulationStopped(override val command: String = Command.SIM_STOP) : InboundMessage

    @Serializable
    data class LoadResource(
        override val command: String = Command.LOAD_RESOURCE,
        val namespace: String? = null,
        val name: String? = null,
        val url: String,
    ) : InboundMessage

    @Serializable
    data class UartData(
        override val command: String = Command.UART_DATA,
        /** UART bytes as JSON numbers. */
        val bytes: List<Int>,
        val part: String? = null,
    ) : InboundMessage {
        fun toByteArray(): ByteArray = bytes.map { it.toByte() }.toByteArray()
    }

    @Serializable
    data class ChipOutput(
        override val command: String = Command.CHIP_OUTPUT,
        val chipName: String,
        val message: String,
    ) : InboundMessage

    /** Request to create or connect the IDE-mediated WiFi gateway. */
    @Serializable
    data class WifiConnect(
        override val command: String = Command.WIFI_CONNECT,
        /** Gateway connection parameters provided by the wcode frontend. */
        val params: String? = null,
    ) : InboundMessage

    /** WiFi frame emitted by Wokwi for the IDE-mediated gateway (JSON number array or base64 text). */
    @Serializable
    data class WifiFrame(
        override val command: String = Command.WIFI_FRAME,
        val frame: JsonElement? = null,
    ) : InboundMessage

    /** Error reported by the simulator's WiFi gateway client. */
    @Serializable
    data class WifiError(
        override val command: String = Command.WIFI_ERROR,
        val error: String? = null,
    ) : InboundMessage

    @Serializable
    data class GdbResponse(
        override val command: String = Command.GDB_RESPONSE,
        val response: String,
        val part: String? = null,
    ) : InboundMessage

    @Serializable
    data class VcdReady(
        override val command: String = Command.VCD_READY,
        val vcd: String = "",
        val sampleCount: Int = 0,
        val channelCount: Int? = null,
    ) : InboundMessage

    @Serializable
    data class VcdError(
        override val command: String = Command.VCD_ERROR,
        val error: String = "",
    ) : InboundMessage

    @Serializable
    data class SdCardExportedFile(
        val name: String,
        /** Base64-encoded file contents. */
        val content: String,
    )

    /** SD card image or files offered by Wokwi for writeback (`base64` text). */
    @Serializable
    data class SdCardExport(
        override val command: String = Command.SDCARD_EXPORT,
        val part: String? = null,
        val image: String? = null,
        val files: List<SdCardExportedFile>? = null,
        val error: String? = null,
    ) : InboundMessage

    /** Updated `diagram.json` content emitted by the embedded visual diagram editor. */
    @Serializable
    data class DiagramChange(
        override val command: String = Command.DIAGRAM_CHANGE,
        val diagram: String,
    ) : InboundMessage

    /** Request from the embedded editor to switch to text mode. */
    @Serializable
    data class DiagramEditAsText(
        override val command: String = Command.DIAGRAM_EDIT_AS_TEXT,
    ) : InboundMessage

    /** Request to open a Wokwi web page in the IDE browser. */
    @Serializable
    data class OpenWokwiUrl(
        override val command: String = Command.OPEN_WOKWI_URL,
        val path: String? = null,
        val subdomain: String? = null,
        val telemetry: String? = null,
    ) : InboundMessage

    /** Fallback for Wokwi commands this plugin version does not model yet. */
    data class Unknown(
        override val command: String,
        val raw: JsonObject,
    ) : InboundMessage
}
