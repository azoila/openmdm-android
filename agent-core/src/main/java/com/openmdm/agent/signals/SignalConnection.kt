package com.openmdm.agent.signals

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.UUID

/**
 * What the server hands a device to listen on its signal topic
 * (`GET /agent/signals/ticket`).
 */
data class SignalTicket(
    val url: String,
    val token: String,
    val topics: List<String>,
    val expiresAt: String,
    /**
     * The MQTT client ID to connect with, stable per device, so the broker
     * replaces a device's stale session when it reconnects. Servers before
     * @openmdm/core 0.14 send none; a random ID is used then.
     */
    val clientId: String? = null,
)

/**
 * One MQTT-over-WebSocket session on a [SignalTicket]: connect with the
 * ticket as the password, subscribe to its topics, and report each message
 * on them until the connection ends. [run] returns why it ended; it never
 * reconnects (that is [SignalChannel]'s job).
 *
 * The [httpClient] is the broker's own client: it must carry the broker
 * host's certificate pins, never the API server's.
 */
class SignalConnection(
    private val httpClient: OkHttpClient,
    private val keepAliveSeconds: Int = DEFAULT_KEEP_ALIVE_SECONDS,
    private val handshakeTimeoutMs: Long = 15_000,
    private val clientIdPrefix: String = "openmdm-agent-",
    /**
     * Milliseconds on a monotonic clock. Never the wall clock: devices that
     * boot with a wrong date get it corrected while connected, and a jump
     * back would stretch the keepalive wait by the size of the jump.
     */
    private val clock: () -> Long = ::monotonicMillis,
) {

    /** Why a session ended. */
    sealed interface End {
        /** The broker answered CONNECT with a non-zero return code (5 = not authorized). */
        data class Refused(val returnCode: Int) : End
        /** The broker refused a topic in the SUBSCRIBE. */
        data class SubscribeRefused(val topics: List<String>) : End
        /** The socket closed or failed. Normal on ignition off and on ticket expiry. */
        data class Dropped(val reason: String) : End
        /** No CONNACK/SUBACK in time, or the broker went quiet past the keepalive. */
        data class TimedOut(val stage: String) : End
        /** The broker sent something that is not MQTT. */
        data class ProtocolError(val reason: String) : End
    }

    private sealed interface Event {
        data object Opened : Event
        class Bytes(val bytes: ByteArray) : Event
        class Closed(val reason: String) : Event
    }

    suspend fun run(
        ticket: SignalTicket,
        onSubscribed: () -> Unit,
        onSignal: () -> Unit,
    ): End {
        require(ticket.topics.isNotEmpty()) { "A signal ticket names at least one topic" }
        val events = Channel<Event>(Channel.UNLIMITED)
        val socket = httpClient.newWebSocket(upgradeRequest(ticket.url), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                events.trySend(Event.Opened)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                events.trySend(Event.Bytes(bytes.toByteArray()))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // MQTT travels in binary frames; a text frame is not MQTT.
                events.trySend(Event.Closed("text frame from broker"))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                events.trySend(Event.Closed("closed by broker: $code $reason".trim()))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(Event.Closed("closed: $code $reason".trim()))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code?.let { " (HTTP $it)" } ?: ""
                events.trySend(Event.Closed("${t.javaClass.simpleName}: ${t.message}$status"))
            }
        })

        val reader = MqttFrameReader()
        val pending = ArrayDeque<MqttPacket>()

        /** The next packet, or an End if the session ended or the deadline passed. */
        suspend fun next(timeoutMs: Long, stage: String): Any {
            pending.removeFirstOrNull()?.let { return it }
            while (true) {
                val event = withTimeoutOrNull(timeoutMs.coerceAtLeast(1)) { events.receive() }
                    ?: return End.TimedOut(stage)
                when (event) {
                    Event.Opened -> continue
                    is Event.Closed -> return End.Dropped(event.reason)
                    is Event.Bytes -> {
                        val packets = try {
                            reader.feed(event.bytes)
                        } catch (e: MqttProtocolException) {
                            return End.ProtocolError(e.message ?: "malformed packet")
                        }
                        if (packets.isEmpty()) continue
                        pending.addAll(packets.drop(1))
                        return packets.first()
                    }
                }
            }
        }

        fun send(bytes: ByteArray): Boolean = socket.send(bytes.toByteString())

        try {
            // Wait for the upgrade, then CONNECT.
            val upgrade: Any = withTimeoutOrNull(handshakeTimeoutMs) {
                when (val event = events.receive()) {
                    Event.Opened -> Event.Opened
                    is Event.Closed -> End.Dropped(event.reason)
                    is Event.Bytes -> End.ProtocolError("bytes before the upgrade completed")
                }
            } ?: End.TimedOut("upgrade")
            if (upgrade is End) return upgrade
            if (!send(connectPacket(ticket))) return End.Dropped("socket closed before CONNECT")

            when (val packet = next(handshakeTimeoutMs, "CONNACK")) {
                is End -> return packet
                is MqttPacket.ConnAck -> if (packet.returnCode != 0) return End.Refused(packet.returnCode)
                else -> return End.ProtocolError("expected CONNACK, got $packet")
            }

            // AWS IoT takes at most 8 topic filters per SUBSCRIBE.
            ticket.topics.chunked(SUBSCRIBE_BATCH).forEachIndexed { index, batch ->
                val packetId = index + 1
                if (!send(MqttPackets.subscribe(packetId, batch))) return End.Dropped("socket closed during SUBSCRIBE")
                while (true) {
                    when (val packet = next(handshakeTimeoutMs, "SUBACK")) {
                        is End -> return packet
                        is MqttPacket.SubAck -> {
                            if (packet.packetId != packetId) continue
                            val refused = batch.filterIndexed { i, _ -> packet.granted.getOrNull(i) == 0x80 }
                            if (refused.isNotEmpty()) return End.SubscribeRefused(refused)
                            break
                        }
                        // A signal can race the SUBACK; keep it for the loop below.
                        is MqttPacket.Publish -> handlePublish(packet, ticket, onSignal, ::send)
                        else -> continue
                    }
                }
            }
            onSubscribed()

            // Keepalive: PINGREQ every keepAlive; give up when the broker has
            // been silent for 1.5x keepAlive, as the broker does for us.
            val keepAliveMs = keepAliveSeconds * 1000L
            var lastHeard = clock()
            var nextPing = lastHeard + keepAliveMs
            while (true) {
                val now = clock()
                val deadline = lastHeard + keepAliveMs * 3 / 2
                if (now >= deadline) return End.TimedOut("keepalive")
                if (now >= nextPing) {
                    if (!send(MqttPackets.PINGREQ)) return End.Dropped("socket closed during PINGREQ")
                    nextPing = now + keepAliveMs
                }
                when (val packet = next(minOf(nextPing, deadline) - now, "idle")) {
                    is End.TimedOut -> continue // time to ping, or to check the deadline
                    is End -> return packet
                    is MqttPacket.Publish -> {
                        lastHeard = clock()
                        handlePublish(packet, ticket, onSignal, ::send)
                    }
                    else -> lastHeard = clock()
                }
            }
        } finally {
            if (!socket.close(1000, null)) socket.cancel()
            events.close()
        }
    }

    private fun handlePublish(
        packet: MqttPacket.Publish,
        ticket: SignalTicket,
        onSignal: () -> Unit,
        send: (ByteArray) -> Boolean,
    ) {
        if (packet.qos == 1) packet.packetId?.let { send(MqttPackets.puback(it)) }
        // Every message on the device's own topic means "sync now"; its body
        // carries no data the device needs.
        if (packet.topic in ticket.topics) onSignal()
    }

    private fun connectPacket(ticket: SignalTicket): ByteArray =
        MqttPackets.connect(
            clientId = clientIdFor(ticket),
            keepAliveSeconds = keepAliveSeconds,
            password = ticket.token,
        )

    internal fun clientIdFor(ticket: SignalTicket): String =
        ticket.clientId?.takeIf { CLIENT_ID.matches(it) }
            ?: (clientIdPrefix + UUID.randomUUID().toString().replace("-", "").take(16))

    companion object {
        /** What the server may hand out as a client ID (as @openmdm/core checks it). */
        private val CLIENT_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")

        /** AWS IoT accepts 30–1200 s. Measure data use on cellular before lowering it. */
        const val DEFAULT_KEEP_ALIVE_SECONDS = 240

        const val SUBSCRIBE_BATCH = 8

        /**
         * The WebSocket upgrade, to the URL exactly as the ticket gives it.
         * An AWS IoT authorizer name stays in the query only: AWS IoT refuses
         * an upgrade that also carries it as a header (403 "Missing
         * authentication", the authorizer never runs).
         */
        internal fun upgradeRequest(url: String): Request =
            Request.Builder().url(url).header("Sec-WebSocket-Protocol", "mqtt").build()
    }
}

/** Milliseconds since an arbitrary point; only differences mean anything. */
internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000
