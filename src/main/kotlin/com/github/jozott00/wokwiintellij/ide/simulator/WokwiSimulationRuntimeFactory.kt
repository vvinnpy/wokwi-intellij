package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.model.FirmwareImage
import com.github.jozott00.wokwiintellij.core.model.SimulationConfig
import com.github.jozott00.wokwiintellij.core.ports.GdbServer
import com.github.jozott00.wokwiintellij.core.ports.ResourceLoader
import com.github.jozott00.wokwiintellij.core.protocol.InboundMessage
import com.github.jozott00.wokwiintellij.core.protocol.OutboundMessage
import com.github.jozott00.wokwiintellij.core.session.BoardStartConfig
import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.core.session.WokwiSessionStartConfig
import com.github.jozott00.wokwiintellij.extensions.disposeByDisposer
import com.github.jozott00.wokwiintellij.ide.services.IntelliJUserNotifier
import com.github.jozott00.wokwiintellij.ide.services.LoadedSimulationConfig
import com.github.jozott00.wokwiintellij.ide.services.SimulationConfigLoader
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.github.jozott00.wokwiintellij.ui.jcef.JcefWokwiView
import com.github.jozott00.wokwiintellij.ui.jcef.WokwiHtmlPageFactory
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.ui.jcef.JBCefApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The lifecycle controller's configuration and browser construction boundary. */
interface SimulationRuntimeFactory {
    suspend fun loadConfig(waitForDebugger: Boolean): LoadedSimulationConfig?
    suspend fun loadFirmware(config: SimulationConfig): FirmwareImage?
    suspend fun ensureBrowserSupported(): Boolean
    suspend fun createRuntime(
        config: LoadedSimulationConfig,
        gdbServer: GdbServer?,
        listener: WokwiSession.Listener,
    ): SimulationRuntime

    fun createStartConfig(config: SimulationConfig, gdbPort: Int?): WokwiSessionStartConfig {
        val encoder = java.util.Base64.getEncoder()
        fun sectionsOf(image: com.github.jozott00.wokwiintellij.core.model.FirmwareImage) =
            image.sections.map { OutboundMessage.FlashSection(it.offset, encoder.encodeToString(it.data)) }
        return WokwiSessionStartConfig(
            license = config.license,
            diagram = config.diagram,
            firmware = config.firmware.buffer,
            firmwareFormat = config.firmware.format.toString(),
            waitForDebugger = config.waitForDebugger,
            gdbPort = gdbPort,
            customChips = config.customChips,
            hidePersonalInfo = config.hidePersonalInfo,
            vcdFile = config.vcdFile,
            boards = if (config.boards.size > 1 || config.boards.any { it.part != null }) {
                config.boards.map { board ->
                    BoardStartConfig(
                        part = requireNotNull(board.part) { "[[mcu]] requires a part id" },
                        firmware = board.firmware.buffer,
                        format = board.firmware.format.toString(),
                        gdbPort = board.gdbPort,
                        rfc2217ServerPort = board.rfc2217ServerPort,
                        sections = sectionsOf(board.firmware),
                        flashSize = board.firmware.flashSize,
                    )
                }
            } else emptyList(),
            sdCardPayloads = config.sdCardPayloads,
            useGateway = config.useGateway,
            firmwareSections = sectionsOf(config.firmware),
            flashSize = config.firmware.flashSize,
        )
    }
}

/** Creates Swing/JCEF objects on the EDT and supplies the service scope to session-owned jobs. */
class WokwiSimulationRuntimeFactory(
    private val coroutineScope: CoroutineScope,
    private val simulationConfigLoader: SimulationConfigLoader,
    private val resourceLoader: ResourceLoader,
    private val userNotifier: UserNotifier = IntelliJUserNotifier,
) : SimulationRuntimeFactory {
    private companion object {
        private val LOG = logger<WokwiSimulationRuntimeFactory>()
    }

    override suspend fun loadConfig(waitForDebugger: Boolean) = simulationConfigLoader.load(waitForDebugger)

    override suspend fun loadFirmware(config: SimulationConfig) =
        simulationConfigLoader.loadFirmware(config.firmware.rootPath)

    override suspend fun ensureBrowserSupported(): Boolean {
        if (JBCefApp.isSupported()) return true
        userNotifier.error("Could not create Wokwi simulator", "JCEF browser is not supported.")
        return false
    }

    @Suppress("AssignedValueIsNeverRead")
    override suspend fun createRuntime(
        config: LoadedSimulationConfig,
        gdbServer: GdbServer?,
        listener: WokwiSession.Listener,
    ): SimulationRuntime {
        var created: WokwiSimulationRuntime? = null
        try {
            return withContext(Dispatchers.EDT) {
                val view = JcefWokwiView(
                    htmlOptions = WokwiHtmlPageFactory.Options(licenseUserId = config.licenseUserId)
                )
                try {
                    val session = WokwiSession(
                        coroutineScope = coroutineScope,
                        transport = view.wokwiTransport,
                        initialConfig = createStartConfig(config.simulationConfig, config.gdbServerPort),
                        resourceLoader = resourceLoader,
                        gdbServer = gdbServer,
                        listener = listener,
                    )
                    val closeables = mutableListOf<AutoCloseable>()

                    // Runtime-owned bridges: WiFi gateway, SD card writeback, diagram editor sync.
                    val gateway = config.netGateway?.let {
                        WokwiGatewayBridge(session, it, userNotifier).also(closeables::add)
                    }
                    session.addListener(object : WokwiSession.Listener {
                        override fun onWifiConnect(params: String?) = gateway?.connectIfNeeded() ?: Unit
                        override fun onWifiFrame(bytes: ByteArray) = gateway?.onWifiFrame(bytes) ?: Unit
                        override fun onWifiError(error: String) = gateway?.onWifiError(error) ?: Unit
                        override fun onSdCardExport(message: InboundMessage.SdCardExport) {
                            SdCardWriteBackListener({ config.sdCards }, userNotifier).onSdCardExport(message)
                        }
                    })
                    session.addListener(DiagramSyncListener({ config.diagramPath }, userNotifier))

                    // Fork patch: expose local TCP serial ports when wokwi.toml asks for one.
                    val boards = config.simulationConfig.boards
                    val multiBoard = boards.size > 1 || boards.any { it.part != null }
                    if (multiBoard) {
                        boards.forEach { board ->
                            val port = board.rfc2217ServerPort ?: return@forEach
                            runCatching { TcpSerialBridge(session, port, board.part) }
                                .onFailure { error -> notifySerialPortError(port, error) }
                                .getOrNull()?.let(closeables::add)
                        }
                    } else {
                        config.rfc2217ServerPort?.let { port ->
                            runCatching { TcpSerialBridge(session, port) }
                                .onFailure { error -> notifySerialPortError(port, error) }
                                .getOrNull()?.let(closeables::add)
                        }
                    }

                    WokwiSimulationRuntime(
                        view = view,
                        session = session,
                        simulationConfig = config.simulationConfig,
                        extraCloseables = closeables,
                    ).also { created = it }
                } catch (error: Throwable) {
                    view.disposeByDisposer()
                    throw error
                }
            }
        } catch (error: Throwable) {
            created?.dispose()
            throw error
        }
    }

    private fun notifySerialPortError(port: Int, error: Throwable) {
        LOG.warn("Failed to open local serial port $port", error)
        userNotifier.error(
            "Failed to open local serial port",
            "Cannot listen on 127.0.0.1:$port for mpremote: ${error.message}",
        )
    }
}
