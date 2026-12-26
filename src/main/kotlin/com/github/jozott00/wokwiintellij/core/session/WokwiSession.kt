package com.github.jozott00.wokwiintellij.core.session

import com.github.jozott00.wokwiintellij.core.ports.GdbEvent
import com.github.jozott00.wokwiintellij.core.ports.GdbServer
import com.github.jozott00.wokwiintellij.core.ports.ResourceLoader
import com.github.jozott00.wokwiintellij.core.ports.WokwiTransport
import com.github.jozott00.wokwiintellij.core.protocol.InboundDecodeResult
import com.github.jozott00.wokwiintellij.core.protocol.InboundMessage
import com.github.jozott00.wokwiintellij.core.protocol.OutboundMessage
import com.github.jozott00.wokwiintellij.core.protocol.ProtocolCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns one Wokwi simulator protocol session.
 *
 * The session is the boundary between IDE-facing code and the Wokwi browser protocol. It subscribes to a
 * [WokwiTransport], waits for Wokwi's readiness message, sends startup payloads, forwards debugger and gateway
 * traffic, responds to resource requests, and reports session output through [Listener].
 *
 * This class intentionally avoids IntelliJ, Swing, and JCEF APIs. Platform code supplies those concerns through
 * [WokwiTransport], [ResourceLoader], [GdbServer], and [Listener].
 */
class WokwiSession(
    coroutineScope: CoroutineScope,
    private val transport: WokwiTransport,
    initialConfig: WokwiSessionStartConfig,
    private val resourceLoader: ResourceLoader,
    private val gdbServer: GdbServer? = null,
    listener: Listener = Listener.NOOP,
) : WokwiTransport.Listener {

    private var eventListener: Listener = listener
    private val sessionJob = SupervisorJob(coroutineScope.coroutineContext[Job])
    private val sessionScope = CoroutineScope(coroutineScope.coroutineContext + sessionJob)
    private var config = initialConfig
    private var browserReady = false
    private var startInvoked = false
    private val stateLock = Any()
    private var disposed = false
    private var startSent = false
    private var debuggerReady = false
    private var simulationStatus: String? = null
    private val resources = Channel<InboundMessage.LoadResource>(Channel.UNLIMITED)
    private val uartDataSinks = CopyOnWriteArrayList<(ByteArray) -> Unit>()
    private val uartDataSinksByPart = CopyOnWriteArrayList<Pair<String, (ByteArray) -> Unit>>()

    init {
        transport.subscribe(this)
        sessionScope.launch { for (request in resources) loadResource(request) }
        gdbServer?.events
            ?.onEach(::handleGdbEvent)
            ?.launchIn(sessionScope)
    }

    /** Attaches an additional session listener (used by runtime-owned gateway/SD-card bridges). */
    fun addListener(extra: Listener) {
        synchronized(stateLock) {
            if (!disposed) eventListener = CompositeListener(eventListener, extra)
        }
    }

    /** Requests simulator startup. */
    fun start() {
        synchronized(stateLock) {
            if (disposed) return
            startInvoked = true
        }
        startInternal()
    }

    /** Replaces the startup payload data used by subsequent [start] calls or readiness-triggered starts. */
    fun updateStartConfig(config: WokwiSessionStartConfig) {
        synchronized(stateLock) {
            if (!disposed) this.config = config
        }
    }

    /** Registers an additional raw UART output consumer (used by the local TCP serial bridge). */
    fun addUartDataSink(sink: (ByteArray) -> Unit) {
        uartDataSinks.addIfAbsent(sink)
    }

    /** Registers a UART output consumer for a specific board part (`[[mcu]]`). */
    fun addUartDataSink(part: String, sink: (ByteArray) -> Unit) {
        uartDataSinksByPart.addIfAbsent(part to sink)
    }

    fun removeUartDataSink(sink: (ByteArray) -> Unit) {
        uartDataSinks.remove(sink)
        uartDataSinksByPart.removeAll { it.second === sink }
    }

    /** Sends input to the main board's UART, or to a specific board when [part] is set. */
    fun sendUartData(bytes: ByteArray, part: String? = null): Boolean = synchronized(stateLock) {
        val initialized = simulationStatus == InboundMessage.Command.SIM_RUN || simulationStatus == InboundMessage.Command.SIM_PAUSE
        if (disposed || !startSent || !initialized || bytes.isEmpty()) {
            return@synchronized false
        }
        transport.send(
            ProtocolCodec.encode(
                OutboundMessage.UartData(bytes = bytes.map { it.toInt() and 0xff }, part = part)
            )
        )
        true
    }

    /** Pauses the running simulation (`gdbBreak`). */
    fun pause(): Boolean = sendIfActive(ProtocolCodec.encode(OutboundMessage.GdbBreak()))

    /** Resumes a paused simulation with the 5.x `sim:resume` command. */
    fun resume(): Boolean = sendIfActive(ProtocolCodec.encode(OutboundMessage.SimResume()))

    /** Stops the simulation inside the iframe while keeping the browser view alive. */
    fun stop(): Boolean = sendIfActive(ProtocolCodec.encode(OutboundMessage.SimStop()))

    /** Asks Wokwi for the logic-analyzer VCD dump, answered by `vcd:ready` / `vcd:error`. */
    fun requestVcd(): Boolean = sendIfActive(ProtocolCodec.encode(OutboundMessage.VcdRequest()))

    /** Sends a raw Ethernet/WiFi frame from the IDE-hosted gateway to Wokwi. */
    fun sendWifiFrame(bytes: ByteArray): Boolean = sendIfActive(
        ProtocolCodec.encode(OutboundMessage.WifiFrame(frame = bytes.map { it.toInt() and 0xff }))
    )

    /** Reports a gateway error to the Wokwi frontend. */
    fun sendWifiError(error: String): Boolean = sendIfActive(
        ProtocolCodec.encode(OutboundMessage.WifiError(error = error))
    )

    /** Opens the embedded visual diagram editor (requires Hobby+ / Pro license). */
    fun openDiagramEditor(): Boolean = synchronized(stateLock) {
        if (disposed || !startSent) return@synchronized false
        val current = config
        transport.send(
            ProtocolCodec.encode(
                OutboundMessage.Editor(
                    diagram = current.diagram,
                    license = current.license,
                    chips = current.customChips.takeIf { it.isNotEmpty() },
                    hidePersonalInfo = current.hidePersonalInfo,
                )
            )
        )
        true
    }

    /** Detaches this session from the transport. */
    fun dispose() {
        synchronized(stateLock) {
            if (disposed) return
            disposed = true
        }
        sessionJob.cancel()
        resources.close()
        uartDataSinks.clear()
        uartDataSinksByPart.clear()
        transport.removeSubscriber(this)
        eventListener.onTerminated()
    }

    override fun messageReceived(message: String): Boolean {
        return !synchronized(stateLock) { disposed } && when (val result = ProtocolCodec.decode(message)) {
            InboundDecodeResult.Empty -> true
            is InboundDecodeResult.Malformed -> {
                eventListener.onMalformedMessage(result)
                false
            }
            is InboundDecodeResult.Decoded -> handleIncomingMessage(result.message)
        }
    }

    private fun handleIncomingMessage(message: InboundMessage): Boolean {
        return when (message) {
            is InboundMessage.Ready -> {
                synchronized(stateLock) { browserReady = true }
                startInternal()
                true
            }
            is InboundMessage.SwitchToBase64 -> {
                eventListener.onSwitchToBase64Requested()
                true
            }
            is InboundMessage.SimulationRunning -> {
                updateSimulationStatus(message.command)
                true
            }
            is InboundMessage.SimulationPaused -> {
                updateSimulationStatus(message.command)
                true
            }
            is InboundMessage.SimulationStopped -> {
                updateSimulationStatus(message.command)
                if (synchronized(stateLock) { config.vcdFile != null }) requestVcd()
                true
            }
            is InboundMessage.LoadResource -> resources.trySend(message).isSuccess
            is InboundMessage.UartData -> {
                val bytes = message.toByteArray()
                if (bytes.isNotEmpty()) {
                    eventListener.onUartData(bytes, message.part)
                    for (sink in uartDataSinks) runCatching { sink(bytes) }
                    for ((sinkPart, sink) in uartDataSinksByPart) {
                        if (sinkPart == message.part) runCatching { sink(bytes) }
                    }
                }
                true
            }
            is InboundMessage.ChipOutput -> {
                eventListener.onChipOutput(message.chipName, message.message)
                true
            }
            is InboundMessage.GdbResponse -> {
                gdbServer?.sendResponse(message.response)
                true
            }
            is InboundMessage.VcdReady -> {
                eventListener.onVcdReady(message.vcd, message.sampleCount)
                true
            }
            is InboundMessage.VcdError -> {
                eventListener.onVcdError(message.error)
                true
            }
            is InboundMessage.WifiConnect -> {
                eventListener.onWifiConnect(message.params)
                true
            }
            is InboundMessage.WifiFrame -> {
                val bytes = decodeFrameBytes(message.frame)
                if (bytes != null) eventListener.onWifiFrame(bytes)
                bytes != null
            }
            is InboundMessage.WifiError -> {
                eventListener.onWifiError(message.error ?: "Unknown gateway error")
                true
            }
            is InboundMessage.SdCardExport -> {
                eventListener.onSdCardExport(message)
                true
            }
            is InboundMessage.DiagramChange -> {
                eventListener.onDiagramChange(message.diagram)
                true
            }
            is InboundMessage.DiagramEditAsText -> {
                eventListener.onDiagramEditAsTextRequested()
                true
            }
            is InboundMessage.OpenWokwiUrl -> {
                eventListener.onOpenWokwiUrl(message.path, message.subdomain)
                true
            }
            is InboundMessage.Unknown -> {
                eventListener.onUnknownMessage(message)
                false
            }
        }
    }

    /** Decodes Wokwi's `wifiFrame` payload: either an array of unsigned byte values or a base64 string. */
    internal fun decodeFrameBytes(frame: kotlinx.serialization.json.JsonElement?): ByteArray? {
        if (frame == null) return null
        return runCatching {
            val primitive = frame as? kotlinx.serialization.json.JsonPrimitive
            if (primitive != null) {
                Base64.getDecoder().decode(primitive.content)
            } else {
                val array = frame as kotlinx.serialization.json.JsonArray
                ByteArray(array.size) { idx -> array[idx].jsonPrimitive.int.toByte() }
            }
        }.getOrNull()
    }

    private fun startInternal() {
        val startConfig = synchronized(stateLock) {
            if (disposed || !browserReady || !startInvoked) return
            debuggerReady = false
            simulationStatus = null
            startSent = true
            config
        }
        val base64 = Base64.getEncoder()
        val boards = startConfig.boards
        val multiBoard = boards.size > 1 || boards.firstOrNull()?.part != null
        val primaryFirmware = boards.firstOrNull()?.firmware ?: startConfig.firmware
        val cmd = ProtocolCodec.encode(
            OutboundMessage.SimulatorStart(
                diagram = startConfig.diagram,
                firmware = base64.encodeToString(primaryFirmware),
                firmwareFormat = startConfig.firmwareFormat,
                license = startConfig.license,
                pause = startConfig.waitForDebugger,
                gdbPort = startConfig.gdbPort ?: boards.firstOrNull()?.gdbPort,
                chips = startConfig.customChips.takeIf { it.isNotEmpty() },
                hidePersonalInfo = startConfig.hidePersonalInfo.takeIf { it },
                useGateway = startConfig.useGateway,
                flashSections = startConfig.firmwareSections.takeIf { it.isNotEmpty() },
                flashSize = startConfig.flashSize,
                mcus = if (multiBoard) boards.map { board ->
                    OutboundMessage.McuPayload(
                        part = board.part,
                        firmware = base64.encodeToString(board.firmware),
                        flashSize = board.flashSize,
                        flashSections = board.sections.takeIf { it.isNotEmpty() },
                    )
                } else null,
                sdcards = startConfig.sdCardPayloads.takeIf { it.isNotEmpty() },
                waitForDebuggers = if (multiBoard) {
                    boards.filter { it.gdbPort != null }.mapNotNull { it.part }.takeIf { it.isNotEmpty() }
                } else null,
            )
        )
        if (sendIfActive(cmd)) eventListener.onStarted(startConfig)
    }

    private suspend fun loadResource(message: InboundMessage.LoadResource) {
        try {
            val resource = Base64.getEncoder().encodeToString(resourceLoader.load(message))
            currentCoroutineContext().ensureActive()
            sendIfActive(ProtocolCodec.encode(OutboundMessage.ResourceData(buffer = resource)))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!synchronized(stateLock) { disposed }) eventListener.onResourceError(message, error)
        }
    }

    private fun updateSimulationStatus(status: String) {
        val notifyDebuggerReady = synchronized(stateLock) {
            if (disposed || !startSent || simulationStatus == status) return
            simulationStatus = status
            val initialized = status == InboundMessage.Command.SIM_RUN || status == InboundMessage.Command.SIM_PAUSE
            (initialized && config.waitForDebugger && config.gdbPort != null && !debuggerReady).also {
                if (it) debuggerReady = true
            }
        }
        when (status) {
            InboundMessage.Command.SIM_RUN -> eventListener.onRunning()
            InboundMessage.Command.SIM_PAUSE -> eventListener.onPaused()
            InboundMessage.Command.SIM_STOP -> eventListener.onStopped()
        }
        if (notifyDebuggerReady) eventListener.onDebuggerReady()
    }

    private fun sendIfActive(message: String): Boolean = synchronized(stateLock) {
        if (disposed) return@synchronized false
        transport.send(message)
        true
    }

    private fun handleGdbEvent(event: GdbEvent) {
        when (event) {
            is GdbEvent.Connected -> sendGdbBreak()
            is GdbEvent.Error -> eventListener.onGdbError(event)
            is GdbEvent.Message -> sendGdbMessage(event.message)
            is GdbEvent.Break -> sendGdbBreak()
        }
    }

    private fun sendGdbMessage(message: String) {
        sendIfActive(ProtocolCodec.encode(OutboundMessage.Gdb(message = message)))
    }

    private fun sendGdbBreak() {
        sendIfActive(ProtocolCodec.encode(OutboundMessage.GdbBreak()))
    }

    /** Session event sink implemented by IDE-facing adapters. */
    interface Listener {
        fun onStarted(config: WokwiSessionStartConfig) {}
        fun onRunning() {}
        fun onPaused() {}
        fun onStopped() {}
        fun onDebuggerReady() {}
        fun onTerminated() {}
        fun onResourceError(message: InboundMessage.LoadResource, error: Throwable) {}
        fun onUartData(bytes: ByteArray, part: String? = null) {}
        fun onChipOutput(chipName: String, message: String) {}
        fun onVcdReady(vcd: String, sampleCount: Int) {}
        fun onVcdError(error: String) {}
        fun onGdbError(error: GdbEvent.Error) {}
        fun onSwitchToBase64Requested() {}
        fun onMalformedMessage(message: InboundDecodeResult.Malformed) {}
        fun onUnknownMessage(message: InboundMessage.Unknown) {}
        fun onUnsupportedMessage(message: InboundMessage) {}

        /** Wokwi requests the IDE-hosted WiFi gateway; [params] is the gateway connection string. */
        fun onWifiConnect(params: String?) {}
        fun onWifiFrame(bytes: ByteArray) {}
        fun onWifiError(error: String) {}

        /** Wokwi offers an SD card image or file list for writeback on simulation stop. */
        fun onSdCardExport(message: InboundMessage.SdCardExport) {}
        fun onDiagramChange(diagram: String) {}
        fun onDiagramEditAsTextRequested() {}
        fun onOpenWokwiUrl(path: String?, subdomain: String?) {}

        companion object {
            val NOOP = object : Listener {}
        }
    }
}

/**
 * Pure startup data for a Wokwi simulator run.
 *
 * IDE-specific file handles and project services should be resolved before constructing this model.
 */
data class WokwiSessionStartConfig(
    val license: String,
    val diagram: String,
    /** Primary board firmware bytes; also used for single-board projects. */
    val firmware: ByteArray,
    val firmwareFormat: String,
    val waitForDebugger: Boolean,
    val gdbPort: Int? = null,
    val customChips: List<com.github.jozott00.wokwiintellij.core.model.CustomChip> = emptyList(),
    val hidePersonalInfo: Boolean = false,
    val vcdFile: String? = null,
    /** Per-board firmware images from `[[mcu]]`; empty means single-board. */
    val boards: List<BoardStartConfig> = emptyList(),
    /** SD card payloads (base64-encoded images/files) ready to send in the `start` message. */
    val sdCardPayloads: List<OutboundMessage.SdCardPayload> = emptyList(),
    val useGateway: Boolean = true,
    /** ESP-IDF flash sections for the primary board. */
    val firmwareSections: List<OutboundMessage.FlashSection> = emptyList(),
    val flashSize: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WokwiSessionStartConfig) return false
        return license == other.license
            && diagram == other.diagram
            && firmware.contentEquals(other.firmware)
            && firmwareFormat == other.firmwareFormat
            && waitForDebugger == other.waitForDebugger
            && gdbPort == other.gdbPort
            && customChips == other.customChips
            && hidePersonalInfo == other.hidePersonalInfo
            && vcdFile == other.vcdFile
            && boards == other.boards
            && sdCardPayloads == other.sdCardPayloads
            && useGateway == other.useGateway
            && firmwareSections == other.firmwareSections
            && flashSize == other.flashSize
    }

    override fun hashCode(): Int {
        var result = license.hashCode()
        result = 31 * result + diagram.hashCode()
        result = 31 * result + firmware.contentHashCode()
        result = 31 * result + firmwareFormat.hashCode()
        result = 31 * result + waitForDebugger.hashCode()
        result = 31 * result + gdbPort.hashCode()
        result = 31 * result + customChips.hashCode()
        result = 31 * result + hidePersonalInfo.hashCode()
        result = 31 * result + vcdFile.hashCode()
        result = 31 * result + boards.hashCode()
        result = 31 * result + sdCardPayloads.hashCode()
        result = 31 * result + useGateway.hashCode()
        result = 31 * result + firmwareSections.hashCode()
        result = 31 * result + flashSize.hashCode()
        return result
    }
}

/** Pure per-board startup data for `[[mcu]]`. */
data class BoardStartConfig(
    val part: String,
    val firmware: ByteArray,
    val format: String,
    val gdbPort: Int? = null,
    val rfc2217ServerPort: Int? = null,
    val sections: List<OutboundMessage.FlashSection> = emptyList(),
    val flashSize: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BoardStartConfig) return false
        return part == other.part && firmware.contentEquals(other.firmware) && format == other.format &&
            gdbPort == other.gdbPort && rfc2217ServerPort == other.rfc2217ServerPort &&
            sections == other.sections && flashSize == other.flashSize
    }

    override fun hashCode(): Int {
        var result = part.hashCode()
        result = 31 * result + firmware.contentHashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + gdbPort.hashCode()
        result = 31 * result + rfc2217ServerPort.hashCode()
        result = 31 * result + sections.hashCode()
        result = 31 * result + flashSize.hashCode()
        return result
    }
}

/** Fans out session events to two listeners without changing the single-listener constructor contract. */
private class CompositeListener(
    private val first: WokwiSession.Listener,
    private val second: WokwiSession.Listener,
) : WokwiSession.Listener {
    override fun onStarted(config: WokwiSessionStartConfig) { first.onStarted(config); second.onStarted(config) }
    override fun onRunning() { first.onRunning(); second.onRunning() }
    override fun onPaused() { first.onPaused(); second.onPaused() }
    override fun onStopped() { first.onStopped(); second.onStopped() }
    override fun onDebuggerReady() { first.onDebuggerReady(); second.onDebuggerReady() }
    override fun onTerminated() { first.onTerminated(); second.onTerminated() }
    override fun onResourceError(message: InboundMessage.LoadResource, error: Throwable) {
        first.onResourceError(message, error); second.onResourceError(message, error)
    }
    override fun onUartData(bytes: ByteArray, part: String?) {
        first.onUartData(bytes, part); second.onUartData(bytes, part)
    }
    override fun onChipOutput(chipName: String, message: String) {
        first.onChipOutput(chipName, message); second.onChipOutput(chipName, message)
    }
    override fun onVcdReady(vcd: String, sampleCount: Int) {
        first.onVcdReady(vcd, sampleCount); second.onVcdReady(vcd, sampleCount)
    }
    override fun onVcdError(error: String) { first.onVcdError(error); second.onVcdError(error) }
    override fun onGdbError(error: GdbEvent.Error) { first.onGdbError(error); second.onGdbError(error) }
    override fun onSwitchToBase64Requested() {
        first.onSwitchToBase64Requested(); second.onSwitchToBase64Requested()
    }
    override fun onMalformedMessage(message: InboundDecodeResult.Malformed) {
        first.onMalformedMessage(message); second.onMalformedMessage(message)
    }
    override fun onUnknownMessage(message: InboundMessage.Unknown) {
        first.onUnknownMessage(message); second.onUnknownMessage(message)
    }
    override fun onUnsupportedMessage(message: InboundMessage) {
        first.onUnsupportedMessage(message); second.onUnsupportedMessage(message)
    }
    override fun onWifiConnect(params: String?) { first.onWifiConnect(params); second.onWifiConnect(params) }
    override fun onWifiFrame(bytes: ByteArray) { first.onWifiFrame(bytes); second.onWifiFrame(bytes) }
    override fun onWifiError(error: String) { first.onWifiError(error); second.onWifiError(error) }
    override fun onSdCardExport(message: InboundMessage.SdCardExport) {
        first.onSdCardExport(message); second.onSdCardExport(message)
    }
    override fun onDiagramChange(diagram: String) { first.onDiagramChange(diagram); second.onDiagramChange(diagram) }
    override fun onDiagramEditAsTextRequested() {
        first.onDiagramEditAsTextRequested(); second.onDiagramEditAsTextRequested()
    }
    override fun onOpenWokwiUrl(path: String?, subdomain: String?) {
        first.onOpenWokwiUrl(path, subdomain); second.onOpenWokwiUrl(path, subdomain)
    }
}
