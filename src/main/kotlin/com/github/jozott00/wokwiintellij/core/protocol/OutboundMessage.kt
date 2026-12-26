package com.github.jozott00.wokwiintellij.core.protocol

import com.github.jozott00.wokwiintellij.core.model.CustomChip
import kotlinx.serialization.Serializable

/**
 * Outbound message sent from the IntelliJ backend to the Wokwi iframe through the browser wrapper.
 *
 * The iframe also sends messages with a `command` field in the opposite direction. Keep this interface for
 * IDE-to-simulator messages; inbound protocol messages have their own typed model.
 */
interface OutboundMessage {
    val command: String

    /**
     * Wire-level command names expected by Wokwi's VS Code-compatible simulator endpoint.
     *
     * These names are part of the Wokwi browser protocol, so changing them changes the messages received by
     * `https://wokwi.com/vscode/wcode`.
     */
    object Command {
        /** Starts or restarts a simulation after Wokwi has sent its readiness `start` message. */
        const val START = "start"

        /** Replies to Wokwi's `loadResource` request with the requested binary/text resource. */
        const val RESOURCE_DATA = "resourceData"

        /** Forwards a remote GDB protocol packet from the IDE-hosted GDB server to Wokwi. */
        const val GDB_MESSAGE = "gdbMessage"

        /** Requests that Wokwi pause/break the running simulation, usually after a debugger connects. */
        const val GDB_BREAK = "gdbBreak"

        /** Forwards console or serial-client input to the simulated UART. */
        const val UART_DATA = "uartData"

        /** Resumes a paused simulation. `gdbBreak` is the corresponding pause command. */
        const val SIM_RESUME = "sim:resume"

        /** Stops the running simulation while keeping the embedded Wokwi iframe alive. */
        const val SIM_STOP = "sim:stop"

        /** Asks Wokwi to produce a VCD dump; answered with `vcd:ready` or `vcd:error`. */
        const val VCD_REQUEST = "vcd:request"

        /** Opens the embedded visual diagram editor (requires Hobby+ / Pro license). */
        const val EDITOR = "editor"

        /** Persists diagram edits made in the embedded editor. */
        const val DIAGRAM_SAVE = "diagramSave"

        /** Raw Ethernet/WiFi frame sent from the IDE-hosted gateway to the simulator. */
        const val WIFI_FRAME = "wifiFrame"

        /** Reports a gateway error to the simulator. */
        const val WIFI_ERROR = "wifiError"
    }

    @Serializable
    data class FlashSection(
        val offset: Int,
        /** Base64-encoded section bytes. */
        val data: String,
    )

    @Serializable
    data class McuPayload(
        val part: String,
        /** Base64-encoded firmware or flash sections. */
        val firmware: String = "",
        val flashSize: String? = null,
        val flashSections: List<FlashSection>? = null,
    )

    @Serializable
    data class SdCardFilePayload(
        val name: String,
        /** Base64-encoded file bytes. */
        val content: String,
    )

    @Serializable
    data class SdCardPayload(
        val part: String? = null,
        val sizeBytes: Long? = null,
        /** Base64-encoded disk image, used for `image` mounts. */
        val image: String? = null,
        /** Files to populate a `folder` mount. */
        val files: List<SdCardFilePayload>? = null,
        /** Requested writeback format: `image` or `files`. */
        val export: String? = null,
    )

    /**
     * Starts or restarts Wokwi in simulator mode.
     *
     * This command is sent by the IDE after the embedded Wokwi iframe completes its wrapper handshake and sends its
     * readiness `start` message. It is also resent when firmware/configuration changes require a simulator restart,
     * or when Wokwi asks the IDE to switch to base64 payloads.
     */
    @Serializable
    data class SimulatorStart(
        override val command: String = Command.START,

        /** Raw `diagram.json` content describing the simulated board, parts, and connections. */
        val diagram: String,

        /** Wokwi license string passed through to the simulator runtime. */
        val license: String,

        /** Firmware payload. Current IntelliJ bridge sends this as base64 text. */
        val firmware: String,

        /** Firmware format understood by Wokwi, for example `bin`, `hex`, or `uf2`. */
        val firmwareFormat: String,

        /** Tells Wokwi that `firmware` is base64 encoded instead of a transferred binary object. */
        val firmwareB64: Boolean = true,

        /** Starts the simulator paused so a debugger can attach before execution continues. */
        val pause: Boolean = false,

        /** Enables IDE-mediated WiFi gateway support. */
        val useGateway: Boolean = true,

        /** Hides Wokwi's built-in serial monitor because the IDE provides its own console/terminal. */
        val disableSerialMonitor: Boolean = true,

        /** Local GDB server port to expose to Wokwi when debugging is enabled. */
        val gdbPort: Int? = null,

        /** Custom chip definitions to load before the simulation starts. */
        val chips: List<CustomChip>? = null,

        /** Requests that Wokwi hide personal information in the simulator UI. */
        val hidePersonalInfo: Boolean? = null,

        /** ESP-IDF flash sections; when present, [ProtocolCodec] emits `firmware` as an array of `{offset,data}`. */
        val flashSections: List<FlashSection>? = null,

        /** Flash size from `flash_settings.flash_size`, e.g. `8MB`. */
        val flashSize: String? = null,

        /** Multi-board payloads from `[[mcu]]`; when present, [firmware] is ignored by Wokwi. */
        val mcus: List<McuPayload>? = null,

        /** SD card mounts from `[[sdcard]]`. */
        val sdcards: List<SdCardPayload>? = null,

        /** Board part IDs whose debuggers should wait before execution starts. */
        val waitForDebuggers: List<String>? = null,
    ) : OutboundMessage

    /**
     * Response to Wokwi's `loadResource` request.
     */
    @Serializable
    data class ResourceData(
        override val command: String = Command.RESOURCE_DATA,
        val buffer: String,
    ) : OutboundMessage

    /** Forwards one remote GDB protocol command from the IDE-hosted GDB server to Wokwi. */
    @Serializable
    data class Gdb(
        override val command: String = Command.GDB_MESSAGE,
        val message: String,
        val part: String? = null,
    ) : OutboundMessage

    /** Requests a debugger break/pause in Wokwi. */
    @Serializable
    data class GdbBreak(
        override val command: String = Command.GDB_BREAK,
        val part: String? = null,
    ) : OutboundMessage

    /** UART input as unsigned JSON byte values. */
    @Serializable
    data class UartData(
        override val command: String = Command.UART_DATA,
        val bytes: List<Int>,
        val part: String? = null,
    ) : OutboundMessage

    /** Resumes a simulation previously paused by [GdbBreak]. */
    @Serializable
    data class SimResume(
        override val command: String = Command.SIM_RESUME,
    ) : OutboundMessage

    /** Stops the simulation without disposing the browser view. */
    @Serializable
    data class SimStop(
        override val command: String = Command.SIM_STOP,
    ) : OutboundMessage

    /** Requests the logic-analyzer VCD dump after the simulation reached the stopped state. */
    @Serializable
    data class VcdRequest(
        override val command: String = Command.VCD_REQUEST,
    ) : OutboundMessage

    /** Opens Wokwi's embedded visual diagram editor. */
    @Serializable
    data class Editor(
        override val command: String = Command.EDITOR,
        val diagram: String,
        val license: String,
        val chips: List<CustomChip>? = null,
        val readonly: Boolean = false,
        val hasTextEditor: Boolean = true,
        val hidePersonalInfo: Boolean = false,
    ) : OutboundMessage

    /** Saves changes made in the embedded diagram editor. */
    @Serializable
    data class DiagramSave(
        override val command: String = Command.DIAGRAM_SAVE,
    ) : OutboundMessage

    /** Sends a raw WiFi/Ethernet frame from the IDE gateway to the simulator. */
    @Serializable
    data class WifiFrame(
        override val command: String = Command.WIFI_FRAME,
        val frame: List<Int>,
    ) : OutboundMessage

    /** Reports a WiFi gateway error to the simulator. */
    @Serializable
    data class WifiError(
        override val command: String = Command.WIFI_ERROR,
        val error: String,
    ) : OutboundMessage
}
