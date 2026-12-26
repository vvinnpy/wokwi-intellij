package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.ports.ResourceLoader
import com.github.jozott00.wokwiintellij.core.ports.WokwiTransport
import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.core.session.WokwiSessionStartConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TcpSerialBridgeTest {

    @Test
    fun `forwards UART bytes in both directions over raw TCP`() {
        val port = freePort()
        val transport = FakeTransport()
        val session = createSession(transport)
        val bridge = TcpSerialBridge(session, port)
        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2000
                val outgoing = "import main\r".encodeToByteArray()
                client.getOutputStream().write(outgoing)
                client.getOutputStream().flush()

                waitUntil { transport.sentMessages.any { it.contains("\"uartData\"") } }
                val payload = transport.sentMessages.first { it.contains("\"uartData\"") }
                assertTrue(payload.contains(outgoing.joinToString(",") { (it.toInt() and 0xFF).toString() }))

                val incoming = byteArrayOf('O'.code.toByte(), 'K'.code.toByte(), '\n'.code.toByte())
                transport.receive("""{"command":"uartData","bytes":[${incoming.joinToString { (it.toInt() and 0xFF).toString() }}]}""")
                assertContentEquals(incoming, client.getInputStream().readExact(incoming.size))
            }
        } finally {
            bridge.close()
            session.dispose()
        }
    }

    @Test
    fun `answers telnet negotiation and doubles IAC bytes in binary mode`() {
        val port = freePort()
        val transport = FakeTransport()
        val session = createSession(transport)
        val bridge = TcpSerialBridge(session, port)
        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2000
                // IAC DO BINARY (0x00), IAC WILL COM_PORT_OPTION (0x2C)
                client.getOutputStream().write(byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x00, 0xFF.toByte(), 0xFB.toByte(), 0x2C))
                client.getOutputStream().flush()
                assertContentEquals(
                    byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x00, 0xFF.toByte(), 0xFD.toByte(), 0x2C),
                    client.getInputStream().readExact(6),
                )

                transport.receive("""{"command":"uartData","bytes":[65,255,66]}""")
                assertContentEquals(byteArrayOf(65, 0xFF.toByte(), 0xFF.toByte(), 66), client.getInputStream().readExact(4))
            }
        } finally {
            bridge.close()
            session.dispose()
        }
    }

    @Test
    fun `completes pyserial rfc2217 handshake and acknowledges port settings`() {
        val port = freePort()
        val transport = FakeTransport()
        val session = createSession(transport)
        val bridge = TcpSerialBridge(session, port)
        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2000
                val out = client.getOutputStream()
                val input = client.getInputStream()
                val iac = 0xFF.toByte()

                // Exact initial negotiation sent by pyserial's serial.rfc2217.Serial.open()
                out.write(
                    byteArrayOf(
                        0xFF.toByte(), 0xFD.toByte(), 0x01, // DO ECHO
                        0xFF.toByte(), 0xFB.toByte(), 0x03, // WILL SGA
                        0xFF.toByte(), 0xFD.toByte(), 0x03, // DO SGA
                        0xFF.toByte(), 0xFD.toByte(), 0x2C, // DO COM_PORT_OPTION
                        0xFF.toByte(), 0xFB.toByte(), 0x2C, // WILL COM_PORT_OPTION
                    ),
                )
                out.flush()
                assertContentEquals(
                    byteArrayOf(
                        0xFF.toByte(), 0xFC.toByte(), 0x01, // WONT ECHO
                        0xFF.toByte(), 0xFE.toByte(), 0x03, // DONT SGA
                        0xFF.toByte(), 0xFC.toByte(), 0x03, // WONT SGA
                        0xFF.toByte(), 0xFB.toByte(), 0x2C, // WILL COM_PORT_OPTION
                        0xFF.toByte(), 0xFD.toByte(), 0x00, // DO BINARY (server initiates)
                        0xFF.toByte(), 0xFB.toByte(), 0x00, // WILL BINARY (server initiates)
                        0xFF.toByte(), 0xFD.toByte(), 0x2C, // DO COM_PORT_OPTION
                    ),
                    input.readExact(21),
                )
                // pyserial answers the two server-initiated BINARY requests; no echo expected back.
                out.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x00, 0xFF.toByte(), 0xFD.toByte(), 0x00))
                out.flush()

                // pyserial _reconfigure_port(): SET_BAUDRATE / SET_DATASIZE / SET_PARITY / SET_STOPSIZE
                val requests = listOf(
                    byteArrayOf(0x01, 0x00, 0x01, 0xC2.toByte(), 0x00), // SET_BAUDRATE 115200
                    byteArrayOf(0x02, 0x08),                            // SET_DATASIZE 8
                    byteArrayOf(0x03, 0x00),                            // SET_PARITY NONE
                    byteArrayOf(0x04, 0x01),                            // SET_STOPSIZE 1
                    byteArrayOf(0x05, 0x01),                            // SET_CONTROL NO_FLOW_CONTROL
                )
                val expectedReplies = listOf(
                    byteArrayOf(0x65, 0x00, 0x01, 0xC2.toByte(), 0x00), // SERVER_SET_BAUDRATE
                    byteArrayOf(0x66, 0x08),                            // SERVER_SET_DATASIZE
                    byteArrayOf(0x67, 0x00),                            // SERVER_SET_PARITY
                    byteArrayOf(0x68, 0x01),                            // SERVER_SET_STOPSIZE
                    byteArrayOf(0x69, 0x01),                            // SERVER_SET_CONTROL
                )
                for ((request, expected) in requests.zip(expectedReplies)) {
                    out.write(byteArrayOf(iac, 0xFA.toByte(), 0x2C) + request + byteArrayOf(iac, 0xF0.toByte()))
                    out.flush()
                    val expectedFrame = byteArrayOf(iac, 0xFA.toByte(), 0x2C) + expected + byteArrayOf(iac, 0xF0.toByte())
                    assertContentEquals(expectedFrame, input.readExact(expectedFrame.size))
                }

                // In BINARY mode, incoming UART bytes must escape 0xFF as IAC IAC.
                transport.receive("""{"command":"uartData","bytes":[72,255,105]}""")
                assertContentEquals(byteArrayOf(72, iac, iac, 105), input.readExact(4))
            }
        } finally {
            bridge.close()
            session.dispose()
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun InputStream.readExact(size: Int): ByteArray {
        val result = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = read(result, offset, size - offset)
            assertTrue(n > 0, "Unexpected EOF after $offset of $size bytes")
            offset += n
        }
        return result
    }

    private fun createSession(transport: FakeTransport): WokwiSession {
        val session = WokwiSession(
            coroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
            transport = transport,
            initialConfig = WokwiSessionStartConfig(
                license = "",
                diagram = "{}",
                firmware = ByteArray(0),
                firmwareFormat = "bin",
                waitForDebugger = false,
            ),
            resourceLoader = ResourceLoader { ByteArray(0) },
        )
        session.start()
        transport.receive("""{"command":"start"}""")
        transport.receive("""{"command":"sim:run"}""")
        return session
    }

    private fun waitUntil(timeoutMs: Long = 2000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(condition(), "Timed out waiting for UART payload")
    }

    private class FakeTransport : WokwiTransport {
        val sentMessages = CopyOnWriteArrayList<String>()
        private val listeners = CopyOnWriteArrayList<WokwiTransport.Listener>()

        override fun send(message: String) {
            sentMessages.add(message)
        }

        override fun subscribe(listener: WokwiTransport.Listener) {
            listeners.add(listener)
        }

        override fun removeSubscriber(listener: WokwiTransport.Listener) {
            listeners.remove(listener)
        }

        override fun dispose() {
            listeners.clear()
        }

        fun receive(message: String): Boolean {
            var handled = true
            for (listener in listeners) {
                if (!listener.messageReceived(message)) handled = false
            }
            return handled
        }
    }
}
