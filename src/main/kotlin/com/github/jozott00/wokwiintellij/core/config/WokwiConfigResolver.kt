package com.github.jozott00.wokwiintellij.core.config

import com.github.jozott00.wokwiintellij.core.ports.ProjectFiles
import java.nio.file.Path

object WokwiConfigResolver {
    private const val DEFAULT_SD_CARD_SIZE = 8L * 1024 * 1024

    fun resolve(
        configFile: Path,
        diagramFile: Path,
        config: WokwiTomlConfig,
        projectFiles: ProjectFiles,
    ): WokwiConfigResolveResult {
        val configDir = configFile.parent ?: Path.of(".")
        val resolvedDiagramPath = diagramFile.normalize()
        val customChips = config.chip.map { chip ->
            val binaryPath = configDir.resolve(chip.binary).normalize()
            val jsonPath = configDir.resolve(chip.binary.removeSuffix(".wasm") + ".json").normalize()
            WokwiResolvedCustomChip(
                name = chip.name,
                binaryPath = binaryPath,
                jsonPath = jsonPath,
            )
        }

        val boards = if (config.mcu.isNotEmpty()) {
            val invalidBoardFields = listOfNotNull(
                config.wokwi.firmware?.let { "firmware" },
                config.wokwi.elf?.let { "elf" },
                config.wokwi.gdbServerPort?.let { "gdbServerPort" },
                config.wokwi.rfc2217ServerPort?.let { "rfc2217ServerPort" },
            )
            if (invalidBoardFields.isNotEmpty()) {
                return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidMcuConfig)
            }
            config.mcu.map { mcu ->
                WokwiResolvedBoard(
                    part = mcu.part,
                    firmwarePath = configDir.resolve(mcu.firmware).normalize(),
                    elfPath = mcu.elf?.let { configDir.resolve(it).normalize() },
                    gdbServerPort = mcu.gdbServerPort,
                    rfc2217ServerPort = mcu.rfc2217ServerPort,
                )
            }
        } else {
            val firmware = config.wokwi.firmware
                ?: return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidFirmwarePath)
            listOf(
                WokwiResolvedBoard(
                    part = null,
                    firmwarePath = configDir.resolve(firmware).normalize(),
                    elfPath = config.wokwi.elf?.let { configDir.resolve(it).normalize() },
                    gdbServerPort = config.wokwi.gdbServerPort,
                    rfc2217ServerPort = config.wokwi.rfc2217ServerPort,
                )
            )
        }

        boards.forEach { board ->
            if (board.elfPath != null && !projectFiles.exists(board.elfPath)) {
                return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidElfPath)
            }
            if (!projectFiles.exists(board.firmwarePath)) {
                return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidFirmwarePath)
            }
        }

        if (!projectFiles.exists(resolvedDiagramPath)) {
            return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidDiagramPath)
        }

        customChips.forEach { chip ->
            if (!projectFiles.exists(chip.binaryPath)) {
                return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidCustomChipBinaryPath)
            }

            if (!projectFiles.exists(chip.jsonPath)) {
                return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidCustomChipJsonPath)
            }
        }

        val sdCards = config.sdcard.map { card ->
            if ((card.folder == null) == (card.image == null)) {
                return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidSdCardConfig)
            }
            val sizeBytes = card.size?.let { parseSize(it) }
                ?: if (card.size == null) DEFAULT_SD_CARD_SIZE
                else return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidSdCardConfig)
            val path = configDir.resolve(card.folder ?: card.image!!).normalize()
            WokwiResolvedSdCard(
                part = card.part,
                source = if (card.folder != null) SdCardSource.FOLDER else SdCardSource.IMAGE,
                path = path,
                sizeBytes = sizeBytes,
                writeback = card.writeback,
            )
        }

        val primary = boards.first()
        return WokwiConfigResolveResult.Success(
            WokwiResolvedConfig(
                firmwarePath = primary.firmwarePath,
                elfPath = primary.elfPath,
                diagramPath = resolvedDiagramPath,
                gdbServerPort = primary.gdbServerPort,
                rfc2217ServerPort = primary.rfc2217ServerPort,
                customChips = customChips,
                vcdFile = config.wokwi.vcdFile,
                boards = boards,
                sdCards = sdCards,
                netGateway = config.net?.gateway,
                netForwards = config.net?.forward?.map { it.local to it.remote } ?: emptyList(),
            )
        )
    }

    /** Parses Wokwi size strings such as `8M`, `512K`, `1G` or a raw byte count. */
    fun parseSize(value: String): Long? {
        val match = Regex("""^\s*(\d+)\s*([kmg]?)b?\s*$""", RegexOption.IGNORE_CASE).matchEntire(value)
            ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null
        val multiplier = when (match.groupValues[2].lowercase()) {
            "k" -> 1024L
            "m" -> 1024L * 1024L
            "g" -> 1024L * 1024L * 1024L
            else -> 1L
        }
        val result = amount * multiplier
        return result.takeIf { it > 0 && it <= 256L * 1024 * 1024 * 1024 }
    }
}

sealed interface WokwiConfigResolveResult {
    data class Success(val config: WokwiResolvedConfig) : WokwiConfigResolveResult
    data class Failure(val error: WokwiConfigResolveError) : WokwiConfigResolveResult
}

data class WokwiResolvedConfig(
    /** Convenience projection of [boards]' first entry for single-board callers. */
    val firmwarePath: Path,
    val elfPath: Path?,
    val diagramPath: Path,
    val gdbServerPort: Int?,
    val rfc2217ServerPort: Int? = null,
    val customChips: List<WokwiResolvedCustomChip> = emptyList(),
    val vcdFile: String? = null,
    val boards: List<WokwiResolvedBoard> = emptyList(),
    val sdCards: List<WokwiResolvedSdCard> = emptyList(),
    val netGateway: String? = null,
    val netForwards: List<Pair<String, String>> = emptyList(),
) {
    val effectiveBoards: List<WokwiResolvedBoard> get() = boards.ifEmpty {
        listOf(WokwiResolvedBoard(null, firmwarePath, elfPath, gdbServerPort, rfc2217ServerPort))
    }
}

data class WokwiResolvedBoard(
    val part: String?,
    val firmwarePath: Path,
    val elfPath: Path?,
    val gdbServerPort: Int?,
    val rfc2217ServerPort: Int?,
)

enum class SdCardSource { FOLDER, IMAGE }

data class WokwiResolvedSdCard(
    val part: String?,
    val source: SdCardSource,
    val path: Path,
    val sizeBytes: Long,
    val writeback: Boolean,
)

data class WokwiResolvedCustomChip(
    val name: String,
    val binaryPath: Path,
    val jsonPath: Path,
)

enum class WokwiConfigResolveError {
    InvalidElfPath,
    InvalidFirmwarePath,
    InvalidDiagramPath,
    InvalidCustomChipBinaryPath,
    InvalidCustomChipJsonPath,
    InvalidMcuConfig,
    InvalidSdCardConfig,
}
