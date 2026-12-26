package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.ide.services.IntelliJUserNotifier
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.intellij.openapi.diagnostic.logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges Wokwi's WiFi frames to a private IoT gateway WebSocket (`[net].gateway`, e.g. `ws://localhost:9011`).
 *
 * The open-source MIT-licensed `wokwi/wokwigw` speaks a simple binary WebSocket protocol: a JSON `aloha` text
 * message on connect, then raw Ethernet frames as binary WebSocket messages in both directions. Sending an
 * `Origin: http://localhost` header satisfies wokwigw's origin check.
 */
class WokwiGatewayBridge(
    private val session: WokwiSession,
    private val gatewayUrl: String,
    private val userNotifier: UserNotifier = IntelliJUserNotifier,
) : AutoCloseable {

    private val client = HttpClient.newHttpClient()
    private val socket = AtomicReference<WebSocket?>(null)
    private val closed = AtomicBoolean(false)
    private val pendingFrames = mutableListOf<ByteArray>()
    private val frameBuffer = java.io.ByteArrayOutputStream()

    fun connectIfNeeded() {
        if (closed.get() || socket.get() != null) return
        val uri = runCatching { URI.create(gatewayUrl) }.getOrElse { error ->
            userNotifier.error("Wokwi: invalid gateway URL", error.message ?: gatewayUrl)
            return
        }
        client.newWebSocketBuilder()
            .header("Origin", "http://localhost")
            .buildAsync(uri, Listener())
            .whenComplete { ws, error ->
                if (error != null) {
                    if (!closed.get()) {
                        LOG.warn("Failed to connect to Wokwi IoT gateway $gatewayUrl", error)
                        userNotifier.error("Wokwi: IoT gateway connection failed", error.message ?: gatewayUrl)
                    }
                    return@whenComplete
                }
                synchronized(this) {
                    if (closed.get()) {
                        ws.abort()
                    } else {
                        socket.set(ws)
                        val queued = pendingFrames.toList()
                        pendingFrames.clear()
                        queued.forEach { ws.sendBinary(ByteBuffer.wrap(it), true) }
                    }
                }
            }
    }

    /** Sends a frame from the simulator to the private gateway. */
    fun onWifiFrame(bytes: ByteArray) {
        if (closed.get()) return
        val ws = socket.get()
        if (ws == null) {
            synchronized(this) {
                if (pendingFrames.size < MAX_PENDING_FRAMES) pendingFrames.add(bytes.copyOf())
            }
            return
        }
        runCatching { ws.sendBinary(ByteBuffer.wrap(bytes), true) }
            .onFailure { LOG.debug("Failed to send WiFi frame to gateway", it) }
    }

    fun onWifiError(error: String) {
        userNotifier.warning("Wokwi: WiFi gateway error", error)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(this) { pendingFrames.clear() }
        socket.getAndSet(null)?.abort()
    }

    private inner class Listener : WebSocket.Listener {
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            // wokwigw sends a single JSON `aloha` message on connect.
            webSocket.request(1)
            return null
        }

        override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            val chunk = ByteArray(data.remaining())
            data.get(chunk)
            synchronized(frameBuffer) { frameBuffer.write(chunk) }
            if (last) {
                val frame = synchronized(frameBuffer) {
                    val bytes = frameBuffer.toByteArray()
                    frameBuffer.reset()
                    bytes
                }
                session.sendWifiFrame(frame)
            }
            webSocket.request(1)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            socket.compareAndSet(webSocket, null)
            if (!closed.get()) {
                LOG.warn("Wokwi IoT gateway WebSocket error", error)
                userNotifier.error("Wokwi: IoT gateway error", error.message ?: gatewayUrl)
            }
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
            socket.compareAndSet(webSocket, null)
            if (!closed.get()) LOG.info("Wokwi IoT gateway disconnected: $statusCode $reason")
            return null
        }
    }

    private companion object {
        private val LOG = logger<WokwiGatewayBridge>()
        private const val MAX_PENDING_FRAMES = 64
    }
}
