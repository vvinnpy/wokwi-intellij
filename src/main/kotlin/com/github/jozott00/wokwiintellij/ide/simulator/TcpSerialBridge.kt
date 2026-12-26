package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.intellij.openapi.diagnostic.logger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Exposes the simulator UART as a loopback TCP serial port for tools such as `mpremote`.
 *
 * Activated only when `[wokwi].rfc2217ServerPort` is present in `wokwi.toml`. One TCP client is served at a time;
 * a new connection replaces the previous one. Both raw `socket://` and telnet/RFC2217 negotiation (`rfc2217://`)
 * are supported: BINARY and COM_PORT_OPTION are accepted, and COM_PORT_OPTION sub-options are acknowledged with
 * the matching SERVER_SET_* reply so pyserial's `rfc2217://` handshake succeeds. Baud rate and control lines are
 * acknowledged but not applied to the simulated UART.
 *
 * This is a self-contained fork patch: deleting this file and reverting the `rfc2217ServerPort` plumbing restores
 * the upstream plugin once upstream implements serial port forwarding natively.
 */
class TcpSerialBridge(
    private val session: WokwiSession,
    port: Int,
    private val part: String? = null,
) : AutoCloseable {

    private val serverSocket = ServerSocket(port, 1, InetAddress.getLoopbackAddress())
    private val currentClient = AtomicReference<Socket?>(null)
    private val closed = AtomicBoolean(false)
    private val binaryMode = AtomicBoolean(false)
    private val uartSink: (ByteArray) -> Unit = ::onUartData

    private val acceptThread = Thread({ acceptLoop() }, "wokwi-serial-accept").apply { isDaemon = true }

    init {
        if (part != null) session.addUartDataSink(part, uartSink) else session.addUartDataSink(uartSink)
        acceptThread.start()
        LOG.info("Wokwi local serial bridge listening on 127.0.0.1:$port${part?.let { " (part=$it)" } ?: ""}")
    }

    /** Forwards UART bytes from the simulator to the currently connected TCP client. */
    fun onUartData(bytes: ByteArray) {
        val client = currentClient.get() ?: return
        try {
            synchronized(this) {
                if (client.isClosed || closed.get()) return
                val out = client.getOutputStream()
                if (binaryMode.get()) {
                    // In telnet BINARY mode 0xFF is reserved for IAC and must be doubled.
                    val escaped = ByteArray(bytes.size + bytes.count { it == IAC.toByte() })
                    var i = 0
                    for (b in bytes) {
                        escaped[i++] = b
                        if (b == IAC.toByte()) escaped[i++] = b
                    }
                    out.write(escaped)
                } else {
                    out.write(bytes)
                }
                out.flush()
            }
        } catch (e: Exception) {
            LOG.debug("Failed to write UART bytes to local serial client", e)
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            try {
                val client = serverSocket.accept()
                client.tcpNoDelay = true
                val previous = currentClient.getAndSet(client)
                binaryMode.set(false)
                previous?.closeQuietly()
                LOG.info("Wokwi local serial client connected: ${client.remoteSocketAddress}")
                Thread({ serveClient(client) }, "wokwi-serial-client").apply {
                    isDaemon = true
                    start()
                }
            } catch (_: Exception) {
                if (!closed.get()) LOG.warn("Wokwi local serial bridge accept failed")
            }
        }
    }

    /** Strips telnet/RFC2217 control bytes from TCP input and forwards the payload to the simulation. */
    private fun serveClient(client: Socket) {
        val input = client.getInputStream()
        val pending = mutableListOf<Byte>()
        var state = State.DATA
        var command = 0
        val subOption = mutableListOf<Byte>()
        val buffer = ByteArray(4096)
        // pyserial leaves BINARY inactive and expects the server to initiate it.
        var binaryInitiated = false

        try {
            while (!closed.get() && !client.isClosed) {
                val count = input.read(buffer)
                if (count < 0) break
                for (index in 0 until count) {
                    val byte = buffer[index].toInt() and 0xFF
                    when (state) {
                        State.DATA -> {
                            if (byte == IAC) state = State.IAC else pending.add(byte.toByte())
                        }
                        State.IAC -> when (byte) {
                            IAC -> { pending.add(IAC.toByte()); state = State.DATA }
                            DO, DONT, WILL, WONT -> { command = byte; state = State.OPTION }
                            SB -> { subOption.clear(); state = State.SUB_OPTION }
                            else -> state = State.DATA
                        }
                        State.OPTION -> {
                            state = State.DATA
                            // Once we have initiated BINARY, ignore pyserial's WILL/DO BINARY echoes
                            // to avoid a redundant negotiation round-trip.
                            val response = if (binaryInitiated && byte == BINARY) null else telnetResponse(command, byte)
                            if (response != null) writeToClient(client, response)
                            if (command == DO && byte == COM_PORT_OPTION && !binaryInitiated && !binaryMode.get()) {
                                binaryInitiated = true
                                writeToClient(
                                    client,
                                    byteArrayOf(
                                        IAC.toByte(), DO.toByte(), BINARY.toByte(),
                                        IAC.toByte(), WILL.toByte(), BINARY.toByte(),
                                    ),
                                )
                            }
                            if (byte == BINARY && (command == DO || command == WILL)) {
                                binaryMode.set(true)
                            }
                        }
                        State.SUB_OPTION -> {
                            if (byte == IAC) state = State.SUB_OPTION_IAC else subOption.add(byte.toByte())
                        }
                        State.SUB_OPTION_IAC -> when (byte) {
                            SE -> {
                                state = State.DATA
                                if (subOption.size >= 2 && subOption[0] == COM_PORT_OPTION.toByte()) {
                                    // pyserial expects `IAC SB COM_PORT_OPTION SERVER_SET_<req> <value> IAC SE`,
                                    // where <req> (e.g. SET_BAUDRATE) is replaced by its server reply code.
                                    val replyCode = serverReplyCode(subOption[1].toInt() and 0xFF)
                                    if (replyCode != null) {
                                        writeToClient(
                                            client,
                                            byteArrayOf(IAC.toByte(), SB.toByte(), COM_PORT_OPTION.toByte(), replyCode.toByte()) +
                                                subOption.drop(2).toByteArray() +
                                                byteArrayOf(IAC.toByte(), SE.toByte()),
                                        )
                                    }
                                }
                                subOption.clear()
                            }
                            IAC -> { subOption.add(IAC.toByte()); state = State.SUB_OPTION }
                            else -> { subOption.add(byte.toByte()); state = State.SUB_OPTION }
                        }
                    }
                }
                if (pending.isNotEmpty()) {
                    val payload = pending.toByteArray()
                    pending.clear()
                    session.sendUartData(payload, part)
                }
            }
        } catch (_: Exception) {
            // Client disconnect or bridge shutdown.
        } finally {
            if (currentClient.compareAndSet(client, null)) binaryMode.set(false)
            client.closeQuietly()
            LOG.info("Wokwi local serial client disconnected: ${client.remoteSocketAddress}")
        }
    }

    private fun writeToClient(client: Socket, bytes: ByteArray) {
        synchronized(this) {
            if (!client.isClosed) {
                client.getOutputStream().write(bytes)
                client.getOutputStream().flush()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        session.removeUartDataSink(uartSink)
        serverSocket.closeQuietly()
        currentClient.getAndSet(null)?.closeQuietly()
        acceptThread.interrupt()
    }

    private fun Socket.closeQuietly() {
        try { close() } catch (_: Exception) { /* ignore */ }
    }

    private fun ServerSocket.closeQuietly() {
        try { close() } catch (_: Exception) { /* ignore */ }
    }

    private enum class State { DATA, IAC, OPTION, SUB_OPTION, SUB_OPTION_IAC }

    private companion object {
        private val LOG = logger<TcpSerialBridge>()
        private const val IAC = 0xFF
        private const val DO = 0xFD
        private const val DONT = 0xFE
        private const val WILL = 0xFB
        private const val WONT = 0xFC
        private const val SB = 0xFA
        private const val SE = 0xF0
        private const val BINARY = 0x00
        private const val COM_PORT_OPTION = 0x2C // RFC 2217 COM PORT CONTROL OPTION (44)

        /** Maps client RFC2217 requests to the corresponding SERVER_SET_* reply codes (RFC 2217 §4). */
        private fun serverReplyCode(request: Int): Int? = when (request) {
            0x01 -> 0x65 // SET_BAUDRATE      -> SERVER_SET_BAUDRATE
            0x02 -> 0x66 // SET_DATASIZE      -> SERVER_SET_DATASIZE
            0x03 -> 0x67 // SET_PARITY        -> SERVER_SET_PARITY
            0x04 -> 0x68 // SET_STOPSIZE      -> SERVER_SET_STOPSIZE
            0x05 -> 0x69 // SET_CONTROL       -> SERVER_SET_CONTROL
            0x06 -> 0x6A // NOTIFY_LINESTATE  -> SERVER_NOTIFY_LINESTATE
            0x07 -> 0x6B // NOTIFY_MODEMSTATE -> SERVER_NOTIFY_MODEMSTATE
            0x08 -> 0x6C // FLOWCONTROL_SUSPEND -> SERVER_FLOWCONTROL_SUSPEND
            0x09 -> 0x6D // FLOWCONTROL_RESUME  -> SERVER_FLOWCONTROL_RESUME
            0x0A -> 0x6E // SET_LINESTATE_MASK  -> SERVER_SET_LINESTATE_MASK
            0x0B -> 0x6F // SET_MODEMSTATE_MASK -> SERVER_SET_MODEMSTATE_MASK
            0x0C -> 0x70 // PURGE_DATA          -> SERVER_PURGE_DATA
            else -> null
        }

        private fun telnetResponse(command: Int, option: Int): ByteArray? = when (command) {
            DO, WILL -> if (option == BINARY || option == COM_PORT_OPTION) {
                byteArrayOf(IAC.toByte(), (if (command == DO) WILL else DO).toByte(), option.toByte())
            } else {
                byteArrayOf(IAC.toByte(), (if (command == DO) WONT else DONT).toByte(), option.toByte())
            }
            DONT -> byteArrayOf(IAC.toByte(), WONT.toByte(), option.toByte())
            WONT -> byteArrayOf(IAC.toByte(), DONT.toByte(), option.toByte())
            else -> null
        }
    }
}
