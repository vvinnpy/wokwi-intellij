package com.github.jozott00.wokwiintellij.core.config

import com.github.jozott00.wokwiintellij.core.ports.ProjectFiles
import java.nio.file.Path

object WokwiConfigResolver {

    fun resolve(
        configFile: Path,
        diagramFile: Path,
        config: WokwiTomlConfig,
        projectFiles: ProjectFiles,
    ): WokwiConfigResolveResult {
        val configDir = configFile.parent ?: Path.of(".")
        val elfPath = config.wokwi.elf?.let { configDir.resolve(it).normalize() }
        val firmwarePath = configDir.resolve(config.wokwi.firmware).normalize()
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

        if (elfPath != null && !projectFiles.exists(elfPath)) {
            return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidElfPath)
        }

        if (!projectFiles.exists(firmwarePath)) {
            return WokwiConfigResolveResult.Failure(WokwiConfigResolveError.InvalidFirmwarePath)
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

        return WokwiConfigResolveResult.Success(
            WokwiResolvedConfig(
                firmwarePath = firmwarePath,
                elfPath = elfPath,
                diagramPath = resolvedDiagramPath,
                gdbServerPort = config.wokwi.gdbServerPort,
                rfc2217ServerPort = config.wokwi.rfc2217ServerPort,
                customChips = customChips,
                vcdFile = config.wokwi.vcdFile,
            )
        )
    }
}

sealed interface WokwiConfigResolveResult {
    data class Success(val config: WokwiResolvedConfig) : WokwiConfigResolveResult
    data class Failure(val error: WokwiConfigResolveError) : WokwiConfigResolveResult
}

data class WokwiResolvedConfig(
    val firmwarePath: Path,
    val elfPath: Path?,
    val diagramPath: Path,
    val gdbServerPort: Int?,
    val rfc2217ServerPort: Int? = null,
    val customChips: List<WokwiResolvedCustomChip> = emptyList(),
    val vcdFile: String? = null,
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
}
