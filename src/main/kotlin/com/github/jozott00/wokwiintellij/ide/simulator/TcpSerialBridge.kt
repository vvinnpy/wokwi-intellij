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
 * a new connection replaces the previous one. Both raw `socket://` and minimal telnet/RFC2217 negotiation
 * (`rfc2217://`) are supported: only BINARY and COM_PORT_OPTION are accepted, no baud rate or control lines.
 *
 * This is a self-contained fork patch: deleting this file and reverting the `rfc2217ServerPort` plumbing restores
 * the upstream plugin once upstream implements serial port forwarding natively.
 */
class TcpSerialBridge(private val session: WokwiSession, port: Int) : AutoCloseable {

    private val serverSocket = ServerSocket(port, 1, InetAddress.getLoopbackAddress())
    private val currentClient = AtomicReference<Socket?>(null)
    private val closed = AtomicBoolean(false)
    private val binaryMode = AtomicBoolean(false)
    private val uartSink: (ByteArray) -> Unit = ::onUartData

    private val acceptThread = Thread({ acceptLoop() }, "wokwi-serial-accept").apply { isDaemon = true }

    init {
        session.addUartDataSink(uartSink)
        acceptThread.start()
        LOG.info("Wokwi local serial bridge listening on 127.0.0.1:$port")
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
                            val response = telnetResponse(command, byte)
                            if (response != null) {
                                writeToClient(client, response)
                                if (byte == BINARY && (command == DO || command == WILL)) {
                                    binaryMode.set(true)
                                }
                            }
                        }
                        State.SUB_OPTION -> {
                            if (byte == IAC) state = State.SUB_OPTION_IAC else subOption.add(byte.toByte())
                        }
                        State.SUB_OPTION_IAC -> when (byte) {
                            SE -> {
                                state = State.DATA
                                if (subOption.size >= 2 && subOption[0] == COM_PORT_OPTION.toByte()) {
                                    // Acknowledge SET_BAUDRATE etc. without changing the simulated UART.
                                    writeToClient(
                                        client,
                                        byteArrayOf(IAC.toByte(), SB.toByte(), COM_PORT_OPTION.toByte(), ACK.toByte()) +
                                            subOption.drop(1).toByteArray() +
                                            byteArrayOf(IAC.toByte(), SE.toByte()),
                                    )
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
                    session.sendUartData(payload)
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
        private const val COM_PORT_OPTION = 0x30
        private const val ACK = 0x00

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
