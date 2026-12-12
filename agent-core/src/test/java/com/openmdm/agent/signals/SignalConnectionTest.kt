package com.openmdm.agent.signals

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * SignalConnection against a scripted broker on MockWebServer: the bytes the
 * agent sends, and how each broker behaviour ends the session.
 */
class SignalConnectionTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** A broker that answers by script. Records every packet the agent sent. */
    private open inner class FakeBroker : WebSocketListener() {
        val received = CopyOnWriteArrayList<MqttPacketIn>()
        private val reader = AgentPacketReader()
        lateinit var socket: WebSocket

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            reader.feed(bytes.toByteArray()).forEach { packet ->
                received += packet
                onPacket(webSocket, packet)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        open fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
            when (packet.type) {
                1 -> ws.send(bytes(0x20, 2, 0, 0)) // CONNACK accepted
                8 -> ws.send(bytes(0x90, 3, packet.body[0].toInt(), packet.body[1].toInt(), 0)) // SUBACK QoS 0
                12 -> ws.send(bytes(0xD0, 0)) // PINGRESP
            }
        }

        fun publish(topic: String, qos: Int = 0, packetId: Int = 0) {
            val t = topic.toByteArray()
            val body = byteArrayOf((t.size shr 8).toByte(), t.size.toByte()) + t +
                (if (qos > 0) byteArrayOf((packetId shr 8).toByte(), packetId.toByte()) else ByteArray(0)) +
                """{"type":"sync"}""".toByteArray()
            socket.send(MqttPackets.packet(0x30 or (qos shl 1), body).toByteString())
        }
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }.toByteString()

    private fun ticket(vararg topics: String = arrayOf("openmdm/devices/d-1/signals")) = SignalTicket(
        url = server.url("/mqtt").toString().replaceFirst("http", "ws") +
            "?x-amz-customauthorizer-name=signals",
        token = "ticket-token",
        topics = topics.toList(),
        expiresAt = "2026-12-10T16:00:00Z",
    )

    private fun connection(keepAliveSeconds: Int = 60, handshakeTimeoutMs: Long = 3_000) = SignalConnection(
        httpClient = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build(),
        keepAliveSeconds = keepAliveSeconds,
        handshakeTimeoutMs = handshakeTimeoutMs,
    )

    @Test
    fun `connects with the ticket, subscribes, and reports signals on its own topic only`() = runBlocking {
        var subscribed = 0
        var signals = 0
        val broker = object : FakeBroker() {
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                super.onPacket(ws, packet)
                if (packet.type == 8) {
                    publish("openmdm/devices/other/signals")
                    publish("openmdm/devices/d-1/signals")
                    publish("openmdm/devices/d-1/signals", qos = 1, packetId = 42)
                }
                // Done once the QoS 1 signal is acknowledged.
                if (packet.type == 4) ws.close(1000, "done")
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))

        val end = connection().run(ticket(), { subscribed++ }, { signals++ })

        assertThat(end).isInstanceOf(SignalConnection.End.Dropped::class.java)
        assertThat(subscribed).isEqualTo(1)
        assertThat(signals).isEqualTo(2)

        val upgrade = server.takeRequest()
        assertThat(upgrade.getHeader("Sec-WebSocket-Protocol")).isEqualTo("mqtt")
        // Query only: AWS IoT refuses the upgrade when the name is also a header.
        assertThat(upgrade.getHeader("x-amz-customauthorizer-name")).isNull()
        assertThat(upgrade.requestUrl?.queryParameter("x-amz-customauthorizer-name")).isEqualTo("signals")

        val connect = broker.received.first { it.type == 1 }
        assertThat(String(connect.body)).contains("ticket-token")
        val subscribe = broker.received.first { it.type == 8 }
        assertThat(String(subscribe.body)).contains("openmdm/devices/d-1/signals")
        // The QoS 1 signal was acknowledged with its packet id.
        val puback = broker.received.first { it.type == 4 }
        assertThat(puback.body.toList()).containsExactly(0.toByte(), 42.toByte()).inOrder()
    }

    @Test
    fun `connects with the client ID the ticket names`() = runBlocking {
        var clientId: String? = null
        val broker = object : FakeBroker() {
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                if (packet.type == 1) {
                    // Variable header is 10 bytes; then the client ID, length-prefixed.
                    val length = ((packet.body[10].toInt() and 0xFF) shl 8) or (packet.body[11].toInt() and 0xFF)
                    clientId = String(packet.body, 12, length)
                }
                super.onPacket(ws, packet)
                if (packet.type == 8) ws.close(1000, "done")
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))

        connection().run(ticket().copy(clientId = "fleet-prod-d-1"), {}, {})

        assertThat(clientId).isEqualTo("fleet-prod-d-1")
    }

    @Test
    fun `falls back to a random client ID when the ticket has none or an unsafe one`() {
        val connection = connection()
        for (given in listOf(null, "", "a*", "a b", "x".repeat(129))) {
            val id = connection.clientIdFor(ticket().copy(clientId = given))
            assertThat(id).matches("^openmdm-agent-[0-9a-f]{16}$")
        }
        assertThat(connection.clientIdFor(ticket().copy(clientId = "ok-1_a.b:c"))).isEqualTo("ok-1_a.b:c")
    }

    @Test
    fun `a refused CONNECT ends with its return code`() = runBlocking {
        val broker = object : FakeBroker() {
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                if (packet.type == 1) ws.send(bytes(0x20, 2, 0, 5)) // not authorized
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))

        val end = connection().run(ticket(), {}, {})

        assertThat(end).isEqualTo(SignalConnection.End.Refused(5))
    }

    @Test
    fun `a refused topic ends the session before it counts as subscribed`() = runBlocking {
        var subscribed = false
        val broker = object : FakeBroker() {
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                when (packet.type) {
                    1 -> ws.send(bytes(0x20, 2, 0, 0))
                    8 -> ws.send(bytes(0x90, 3, 0, 1, 0x80))
                }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))

        val end = connection().run(ticket(), { subscribed = true }, {})

        assertThat(end).isEqualTo(SignalConnection.End.SubscribeRefused(listOf("openmdm/devices/d-1/signals")))
        assertThat(subscribed).isFalse()
    }

    @Test
    fun `subscribes in batches of eight`() = runBlocking {
        val topics = (1..10).map { "t/$it" }.toTypedArray()
        val broker = object : FakeBroker() {
            var subacks = 0
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                super.onPacket(ws, packet)
                if (packet.type == 8 && ++subacks == 2) ws.close(1000, null)
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))

        connection().run(ticket(*topics), {}, {})

        val subscribes = broker.received.filter { it.type == 8 }
        assertThat(subscribes).hasSize(2)
        assertThat(String(subscribes[0].body)).contains("t/8")
        assertThat(String(subscribes[0].body)).doesNotContain("t/9")
        assertThat(String(subscribes[1].body)).contains("t/10")
    }

    @Test
    fun `pings at the keepalive and stays up while the broker answers`() = runBlocking {
        val broker = object : FakeBroker() {
            var pings = 0
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                super.onPacket(ws, packet)
                if (packet.type == 12 && ++pings == 2) ws.close(1000, null)
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))
        val started = System.currentTimeMillis()

        val end = connection(keepAliveSeconds = 1).run(ticket(), {}, {})

        assertThat(end).isInstanceOf(SignalConnection.End.Dropped::class.java)
        assertThat(broker.received.count { it.type == 12 }).isEqualTo(2)
        assertThat(System.currentTimeMillis() - started).isAtLeast(1_900)
    }

    @Test
    fun `gives up on a broker silent past one and a half keepalives`() = runBlocking {
        val broker = object : FakeBroker() {
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                if (packet.type != 12) super.onPacket(ws, packet) // never answers PINGREQ
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))
        val started = System.currentTimeMillis()

        val end = connection(keepAliveSeconds = 1).run(ticket(), {}, {})

        assertThat(end).isEqualTo(SignalConnection.End.TimedOut("keepalive"))
        assertThat(System.currentTimeMillis() - started).isIn(com.google.common.collect.Range.closed(1_400L, 4_000L))
    }

    @Test
    fun `times out a broker that never answers CONNECT`() = runBlocking {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )

        val end = connection(handshakeTimeoutMs = 500).run(ticket(), {}, {})

        assertThat(end).isEqualTo(SignalConnection.End.TimedOut("CONNACK"))
    }

    @Test
    fun `reports a failed upgrade as dropped`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))

        val end = connection().run(ticket(), {}, {})

        assertThat(end).isInstanceOf(SignalConnection.End.Dropped::class.java)
        assertThat((end as SignalConnection.End.Dropped).reason).contains("403")
    }

    @Test
    fun `ends on bytes that are not MQTT`() = runBlocking {
        val broker = object : FakeBroker() {
            override fun onPacket(ws: WebSocket, packet: MqttPacketIn) {
                if (packet.type == 1) ws.send(bytes(0x20, 0xFF, 0xFF, 0xFF, 0xFF, 0x01))
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(broker))

        val end = connection().run(ticket(), {}, {})

        assertThat(end).isInstanceOf(SignalConnection.End.ProtocolError::class.java)
    }
}

/** A packet the agent sent, as the fake broker sees it. */
internal class MqttPacketIn(val type: Int, val body: ByteArray)

/** Minimal reader for agent-to-broker packets (the agent's reader reads the other direction). */
internal class AgentPacketReader {
    private var buffer = ByteArray(0)

    fun feed(bytes: ByteArray): List<MqttPacketIn> {
        buffer += bytes
        val out = mutableListOf<MqttPacketIn>()
        while (buffer.size >= 2) {
            var length = 0
            var multiplier = 1
            var index = 1
            while (true) {
                if (index >= buffer.size) return out
                val b = buffer[index].toInt() and 0xFF
                length += (b and 0x7F) * multiplier
                multiplier *= 128
                index++
                if (b and 0x80 == 0) break
            }
            if (buffer.size < index + length) return out
            out += MqttPacketIn((buffer[0].toInt() and 0xFF) shr 4, buffer.copyOfRange(index, index + length))
            buffer = buffer.copyOfRange(index + length, buffer.size)
        }
        return out
    }
}
