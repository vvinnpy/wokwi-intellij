package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.ports.ResourceLoader
import com.github.jozott00.wokwiintellij.core.ports.WokwiTransport
import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.core.session.WokwiSessionStartConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
                val reply = ByteArray(incoming.size)
                var read = 0
                while (read < reply.size) {
                    val n = client.getInputStream().read(reply, read, reply.size - read)
                    assertTrue(n > 0)
                    read += n
                }
                assertContentEquals(incoming, reply)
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
                // IAC DO BINARY (0x00), IAC WILL COM_PORT_OPTION (0x30)
                client.getOutputStream().write(byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x00, 0xFF.toByte(), 0xFB.toByte(), 0x30))
                client.getOutputStream().flush()
                val input = client.getInputStream()
                val negotiation = ByteArray(6)
                var read = 0
                while (read < negotiation.size) {
                    val n = input.read(negotiation, read, negotiation.size - read)
                    assertTrue(n > 0)
                    read += n
                }
                assertContentEquals(
                    byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x00, 0xFF.toByte(), 0xFD.toByte(), 0x30),
                    negotiation,
                )

                transport.receive("""{"command":"uartData","bytes":[65,255,66]}""")
                val escaped = ByteArray(4)
                read = 0
                while (read < escaped.size) {
                    val n = input.read(escaped, read, escaped.size - read)
                    assertTrue(n > 0)
                    read += n
                }
                assertContentEquals(byteArrayOf(65, 0xFF.toByte(), 0xFF.toByte(), 66), escaped)
            }
        } finally {
            bridge.close()
            session.dispose()
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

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
