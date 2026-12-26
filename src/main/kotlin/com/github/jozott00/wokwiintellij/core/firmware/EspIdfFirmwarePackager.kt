package com.github.jozott00.wokwiintellij.core.firmware

import com.github.jozott00.wokwiintellij.core.ports.ProjectFiles
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path

object EspIdfFirmwarePackager {
    private const val MAX_FIRMWARE_SIZE = 16 * 1024 * 1024
    private const val ERROR_TITLE = "Failed to build image from flasher_args.json"

    private val jsonParser = Json { ignoreUnknownKeys = true }

    fun pack(flasherArgs: Path, projectFiles: ProjectFiles): FirmwarePackResult {
        fun error(message: String) = FirmwarePackResult.Failure(FirmwarePackError(ERROR_TITLE, message))

        val flasherJson = try {
            jsonParser.decodeFromString<FlasherJson>(projectFiles.readString(flasherArgs))
        } catch (_: IllegalArgumentException) {
            return error("Unable to parse content of flasher_args.json")
        }

        if (flasherJson.flashFiles.isEmpty()) {
            return error("No firmware parts were listed in flasher_args.json")
        }

        val partPaths = mutableListOf<Path>()
        val firmwareParts = flasherJson.flashFiles.entries.map { entry ->
            val offset = entry.key.removePrefix("0x").toIntOrNull(16)
                ?: return error("Offset '${entry.key}' is invalid")

            val partFile = flasherArgs.parent.resolve(entry.value).normalize()
            if (!projectFiles.exists(partFile)) {
                return error("Firmware part '${entry.value}' could not be found.")
            }

            partPaths.add(partFile)
            FirmwareSection(offset, projectFiles.readBytes(partFile))
        }

        val firmwareSize = firmwareParts.maxOf { it.offset + it.data.size }
        if (firmwareSize > MAX_FIRMWARE_SIZE) {
            return error(
                "Firmware size ($firmwareSize bytes) exceeds the maximum supported size ($MAX_FIRMWARE_SIZE bytes)"
            )
        }

        val firmwareData = ByteArray(firmwareSize)
        firmwareParts.forEach { part ->
            part.data.copyInto(firmwareData, part.offset)
        }

        return FirmwarePackResult.Success(
            image = firmwareData,
            watchPaths = partPaths,
            sections = firmwareParts,
            flashSize = flasherJson.flashSettings?.flashSize,
        )
    }
}

/** One ESP-IDF flash section written at an absolute offset in the flash chip. */
data class FirmwareSection(
    val offset: Int,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FirmwareSection) return false
        return offset == other.offset && data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * offset + data.contentHashCode()
}

sealed interface FirmwarePackResult {
    data class Success(
        val image: ByteArray,
        val watchPaths: List<Path>,
        /** Preserved flash sections for the 5.x segmented `firmware` array protocol. */
        val sections: List<FirmwareSection> = emptyList(),
        /** Flash size declared by `flash_settings.flash_size`, e.g. `8MB`. */
        val flashSize: String? = null,
    ) : FirmwarePackResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Success) return false
            return image.contentEquals(other.image)
                && watchPaths == other.watchPaths
                && sections == other.sections
                && flashSize == other.flashSize
        }

        override fun hashCode(): Int {
            var result = image.contentHashCode()
            result = 31 * result + watchPaths.hashCode()
            result = 31 * result + sections.hashCode()
            result = 31 * result + flashSize.hashCode()
            return result
        }
    }

    data class Failure(
        val error: FirmwarePackError,
    ) : FirmwarePackResult
}

data class FirmwarePackError(
    val title: String,
    val message: String,
)

@Serializable
private data class FlasherJson(
    @SerialName("flash_files")
    val flashFiles: Map<String, String> = emptyMap(),
    @SerialName("flash_settings")
    val flashSettings: FlashSettingsJson? = null,
)

@Serializable
private data class FlashSettingsJson(
    @SerialName("flash_size")
    val flashSize: String? = null,
)
