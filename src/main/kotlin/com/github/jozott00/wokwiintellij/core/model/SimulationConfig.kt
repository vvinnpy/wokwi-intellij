package com.github.jozott00.wokwiintellij.core.model

import com.github.jozott00.wokwiintellij.core.config.SdCardSource
import com.github.jozott00.wokwiintellij.core.firmware.FirmwareSection
import com.github.jozott00.wokwiintellij.core.protocol.OutboundMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.nio.file.Path

data class SimulationConfig(
    val license: String,
    val diagram: String,
    val firmware: FirmwareImage,
    val waitForDebugger: Boolean = false,
    val customChips: List<CustomChip> = emptyList(),
    val hidePersonalInfo: Boolean = false,
    /** Optional logic-analyzer dump file name from `wokwi.toml`. */
    val vcdFile: String? = null,
    /** All boards to simulate; empty means a single board described by [firmware]. */
    val boards: List<BoardSimulationConfig> = emptyList(),
    /** SD card mounts from `[[sdcard]]`. */
    val sdCards: List<SdCardSimulationConfig> = emptyList(),
    /** Private IoT gateway URL from `[net].gateway`, e.g. `ws://localhost:9011`. */
    val netGateway: String? = null,
    /** TCP port forwards from `[[net.forward]]`. */
    val netForwards: List<Pair<String, String>> = emptyList(),
    /** Enables the IDE-hosted WiFi gateway (`useGateway` in the Wokwi start message). */
    val useGateway: Boolean = true,
    /** Pre-encoded base64 SD card payloads sent in the Wokwi `start` message. */
    val sdCardPayloads: List<OutboundMessage.SdCardPayload> = emptyList(),
) {
    val effectiveBoards: List<BoardSimulationConfig> get() = boards.ifEmpty {
        listOf(BoardSimulationConfig(null, firmware, null, null))
    }
}

/** Firmware and per-board ports for one entry of `[[mcu]]`. */
data class BoardSimulationConfig(
    val part: String?,
    val firmware: FirmwareImage,
    val gdbPort: Int? = null,
    val rfc2217ServerPort: Int? = null,
)

/** Resolved SD card configuration passed to the session and writeback listener. */
data class SdCardSimulationConfig(
    val part: String?,
    val source: SdCardSource,
    val path: Path,
    val sizeBytes: Long,
    val writeback: Boolean,
)

data class FirmwareImage(
    val buffer: ByteArray,
    val format: FirmwareFormat,
    val rootPath: Path,
    val isFlasherFile: Boolean,
    val size: UInt,
    val watchPaths: List<Path>,
    /** ESP-IDF flash sections; non-empty when [isFlasherFile] is true. */
    val sections: List<FirmwareSection> = emptyList(),
    val flashSize: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FirmwareImage) return false
        return buffer.contentEquals(other.buffer)
            && format == other.format
            && rootPath == other.rootPath
            && isFlasherFile == other.isFlasherFile
            && size == other.size
            && watchPaths == other.watchPaths
            && sections == other.sections
            && flashSize == other.flashSize
    }

    override fun hashCode(): Int {
        var result = buffer.contentHashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + rootPath.hashCode()
        result = 31 * result + isFlasherFile.hashCode()
        result = 31 * result + size.hashCode()
        result = 31 * result + watchPaths.hashCode()
        result = 31 * result + sections.hashCode()
        result = 31 * result + flashSize.hashCode()
        return result
    }
}

enum class FirmwareFormat {
    HEX,
    UF2,
    BIN;

    override fun toString() = name.lowercase()
}

@Serializable
data class CustomChip(
    val name: String,
    val binaryBase64: String,
    val json: JsonElement,
)
