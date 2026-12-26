package com.github.jozott00.wokwiintellij.ide.services

import com.github.jozott00.wokwiintellij.ide.config.WokwiProjectConfigResolver
import com.github.jozott00.wokwiintellij.core.config.SdCardSource
import com.github.jozott00.wokwiintellij.core.config.WokwiResolvedCustomChip
import com.github.jozott00.wokwiintellij.core.firmware.EspIdfFirmwarePackager
import com.github.jozott00.wokwiintellij.core.firmware.FirmwareFormatDetector
import com.github.jozott00.wokwiintellij.core.firmware.FirmwarePackResult
import com.github.jozott00.wokwiintellij.core.model.BoardSimulationConfig
import com.github.jozott00.wokwiintellij.core.model.CustomChip
import com.github.jozott00.wokwiintellij.core.model.FirmwareImage
import com.github.jozott00.wokwiintellij.core.model.SdCardSimulationConfig
import com.github.jozott00.wokwiintellij.core.model.SimulationConfig
import com.github.jozott00.wokwiintellij.core.ports.ProjectFiles
import com.github.jozott00.wokwiintellij.core.protocol.OutboundMessage
import com.github.jozott00.wokwiintellij.services.LicenseService
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.github.jozott00.wokwiintellij.states.WokwiSettingsState
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Fully loaded simulator startup data.
 *
 * [simulationConfig] is the runtime payload passed toward the browser/session layer. [gdbServerPort] is kept separate
 * because it configures the local IntelliJ-side GDB server and is not part of the browser startup payload.
 */
data class LoadedSimulationConfig(
    val simulationConfig: SimulationConfig,
    val gdbServerPort: Int?,
    val rfc2217ServerPort: Int? = null,
    val licenseUserId: String? = null,
    val sdCards: List<SdCardSimulationConfig> = emptyList(),
    val netGateway: String? = null,
    val netForwards: List<Pair<String, String>> = emptyList(),
    val diagramPath: Path? = null,
)

/** Project-level loader that turns `wokwi.toml` into runtime simulation data. */
@Service(Service.Level.PROJECT)
class SimulationConfigLoader(val project: Project) {

    private var licenseService: LicenseService = ApplicationManager.getApplication().service<WokwiLicensingService>()
    private val userNotifier: UserNotifier = IntelliJUserNotifier
    private val settingsState by lazy { project.service<WokwiSettingsState>() }
    private val projectFiles: ProjectFiles = IntelliJProjectFiles
    private val configResolver = WokwiProjectConfigResolver(project, projectFiles)
    private val json = Json { ignoreUnknownKeys = false }

    suspend fun load(waitForDebugger: Boolean): LoadedSimulationConfig? {
        val config = configResolver.resolve(
            settingsState.wokwiConfigPath,
            settingsState.wokwiDiagramPath
        ) ?: return null

        val license = loadLicense() ?: return null
        val diagram = withContext(Dispatchers.IO) { projectFiles.readString(config.diagramPath) }
        val firmware = loadFirmware(config.firmwarePath) ?: return null
        val customChips = loadCustomChips(config.customChips) ?: return null
        val sdCards = config.sdCards.map { card ->
            SdCardSimulationConfig(card.part, card.source, card.path, card.sizeBytes, card.writeback)
        }
        val sdCardPayloads = withContext(Dispatchers.IO) { buildSdCardPayloads(sdCards) }
        val boards = config.boards.map { board ->
            val boardFirmware = if (board.firmwarePath == config.firmwarePath) firmware
            else loadFirmware(board.firmwarePath) ?: return null
            BoardSimulationConfig(board.part, boardFirmware, board.gdbServerPort, board.rfc2217ServerPort)
        }

        return LoadedSimulationConfig(
            simulationConfig = SimulationConfig(
                license = license,
                diagram = diagram,
                firmware = firmware,
                waitForDebugger = waitForDebugger,
                customChips = customChips,
                hidePersonalInfo = settingsState.hidePersonalInfo,
                vcdFile = config.vcdFile,
                boards = boards,
                sdCards = sdCards,
                netGateway = config.netGateway,
                netForwards = config.netForwards,
                useGateway = true,
                sdCardPayloads = sdCardPayloads,
            ),
            gdbServerPort = config.gdbServerPort,
            rfc2217ServerPort = config.rfc2217ServerPort,
            licenseUserId = licenseService.parseLicense(license)?.userId,
            sdCards = sdCards,
            netGateway = config.netGateway,
            netForwards = config.netForwards,
            diagramPath = config.diagramPath,
        )
    }

    /** Loads and classifies the firmware image at [firmwarePath]. */
    suspend fun loadFirmware(firmwarePath: Path): FirmwareImage? = withContext(Dispatchers.IO) {
        val firmwareFile = firmwarePath.normalize()
        if (!projectFiles.exists(firmwareFile)) {
            userNotifier.error(
                title = "Failed to load firmware",
                message = "Firmware `$firmwarePath` does not exist and therefore cannot be loaded for simulation.",
            )
            return@withContext null
        }

        val isFlasherArgsFile = firmwareFile.fileName.toString() == "flasher_args.json"
        val watchPaths = mutableListOf(firmwareFile)

        val packed = if (isFlasherArgsFile) {
            when (val result = EspIdfFirmwarePackager.pack(firmwareFile, projectFiles)) {
                is FirmwarePackResult.Failure -> {
                    userNotifier.error(title = result.error.title, message = result.error.message)
                    return@withContext null
                }
                is FirmwarePackResult.Success -> result
            }.also { watchPaths.addAll(it.watchPaths) }
        } else null

        val buffer = packed?.image ?: projectFiles.readBytes(firmwareFile)
        val format = FirmwareFormatDetector.detect(firmwareFile, buffer)

        FirmwareImage(
            buffer = buffer,
            format = format,
            rootPath = firmwareFile,
            isFlasherFile = isFlasherArgsFile,
            size = buffer.size.toUInt(),
            watchPaths = watchPaths,
            sections = packed?.sections ?: emptyList(),
            flashSize = packed?.flashSize,
        )
    }

    /** Builds base64 `sdcards` entries for the Wokwi `start` message. */
    private fun buildSdCardPayloads(cards: List<SdCardSimulationConfig>): List<OutboundMessage.SdCardPayload> =
        cards.map { card ->
            when (card.source) {
                SdCardSource.IMAGE -> {
                    val image = if (projectFiles.exists(card.path)) {
                        Base64.getEncoder().encodeToString(projectFiles.readBytes(card.path))
                    } else null
                    OutboundMessage.SdCardPayload(
                        part = card.part,
                        sizeBytes = card.sizeBytes,
                        image = image,
                        export = if (card.writeback) "image" else null,
                    )
                }
                SdCardSource.FOLDER -> {
                    val files = if (projectFiles.exists(card.path)) {
                        listCardFiles(card.path).map { relative ->
                            val content = projectFiles.readBytes(card.path.resolve(relative))
                            OutboundMessage.SdCardFilePayload(
                                name = relative,
                                content = Base64.getEncoder().encodeToString(content),
                            )
                        }
                    } else emptyList()
                    OutboundMessage.SdCardPayload(
                        part = card.part,
                        sizeBytes = card.sizeBytes,
                        files = files,
                        export = if (card.writeback) "files" else null,
                    )
                }
            }
        }

    private fun listCardFiles(root: Path): List<String> {
        val skipDirs = setOf(".git")
        val skipFiles = setOf(".DS_Store", "Thumbs.db", "desktop.ini")
        val result = mutableListOf<String>()
        fun walk(dir: Path, prefix: String) {
            val stream = Files.list(dir) ?: return
            stream.use { entries ->
                entries.sorted().forEach { entry ->
                    val name = entry.fileName.toString()
                    val relative = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (Files.isDirectory(entry)) {
                        if (name !in skipDirs) walk(entry, relative)
                    } else if (name !in skipFiles) {
                        result.add(relative)
                    }
                }
            }
        }
        if (Files.isDirectory(root)) walk(root, "")
        return result
    }

    private suspend fun loadCustomChips(chips: List<WokwiResolvedCustomChip>): List<CustomChip>? =
        withContext(Dispatchers.IO) {
            chips.map { chip ->
                val binary = readCustomChipBinary(chip) ?: return@withContext null
                val jsonConfig = readCustomChipJson(chip) ?: return@withContext null

                CustomChip(
                    name = chip.name,
                    binaryBase64 = Base64.getEncoder().encodeToString(binary),
                    json = jsonConfig,
                )
            }
        }

    private fun readCustomChipBinary(chip: WokwiResolvedCustomChip): ByteArray? {
        if (!projectFiles.exists(chip.binaryPath)) {
            userNotifier.error(
                title = "Failed to load custom chip",
                message = "Custom chip WASM `${chip.binaryPath}` does not exist and therefore cannot be loaded for simulation.",
            )
            return null
        }

        val buffer = projectFiles.readBytes(chip.binaryPath)
        if (buffer.isEmpty()) {
            userNotifier.error(
                title = "Failed to load custom chip",
                message = "Custom chip WASM `${chip.binaryPath}` is empty and therefore cannot be loaded for simulation.",
            )
            return null
        }

        return buffer
    }

    private fun readCustomChipJson(chip: WokwiResolvedCustomChip) =
        try {
            json.parseToJsonElement(projectFiles.readString(chip.jsonPath))
        } catch (e: SerializationException) {
            userNotifier.error(
                title = "Failed to load custom chip",
                message = "Custom chip JSON `${chip.jsonPath}` is invalid. Full error message: ${e.message}",
            )
            null
        }

    private suspend fun loadLicense() = licenseService.loadAndCheckLicense()
        .onLeft {
            userNotifier.error(title = it.title, message = it.message)
        }.getOrNull()
}
