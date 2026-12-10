package com.openmdm.agent.signals

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * SignalConnection against a real broker over MQTT-over-WebSocket. Skipped
 * unless SIGNALS_TEST_BROKER_WS is set, e.g. to `ws://localhost:9001` for a
 * Mosquitto with a websockets listener. The broker must accept anonymous
 * clients: this checks delivery, not authorization.
 */
class SignalConnectionBrokerTest {

    private val brokerUrl: String? = System.getenv("SIGNALS_TEST_BROKER_WS")

    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    /** Publishes [count] QoS 1 messages to [topic] as a separate MQTT client. */
    private fun publish(topic: String, count: Int) {
        val acked = CountDownLatch(count)
        val connected = CountDownLatch(1)
        val reader = MqttFrameReader()
        val socket = http.newWebSocket(
            Request.Builder().url(brokerUrl!!).header("Sec-WebSocket-Protocol", "mqtt").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    reader.feed(bytes.toByteArray()).forEach {
                        when (it) {
                            is MqttPacket.ConnAck -> connected.countDown()
                            is MqttPacket.Other -> if (it.type == 4) acked.countDown() // PUBACK
                            else -> Unit
                        }
                    }
                }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(MqttPackets.connect("pub-${UUID.randomUUID()}".take(23), 30).toByteString())
                }
            },
        )
        assertThat(connected.await(5, TimeUnit.SECONDS)).isTrue()
        repeat(count) { i ->
            val t = topic.toByteArray()
            val body = byteArrayOf((t.size shr 8).toByte(), t.size.toByte()) + t +
                byteArrayOf(0, (i + 1).toByte()) + """{"type":"sync"}""".toByteArray()
            socket.send(MqttPackets.packet(0x32, body).toByteString())
        }
        assertThat(acked.await(5, TimeUnit.SECONDS)).isTrue()
        socket.send(MqttPackets.DISCONNECT.toByteString())
        socket.close(1000, null)
    }

    @Test
    fun `receives the signals published to its topic, and only those`() = runBlocking {
        assumeTrue("SIGNALS_TEST_BROKER_WS not set", brokerUrl != null)
        val prefix = "t-${UUID.randomUUID()}"
        val own = "$prefix/devices/d-1/signals"
        val ticket = SignalTicket(brokerUrl!!, "unused-by-anonymous-broker", listOf(own), "2099-01-01T00:00:00Z")
        val subscribed = CompletableDeferred<Unit>()
        val gotThree = CompletableDeferred<Unit>()
        var signals = 0

        val connection = SignalConnection(http, keepAliveSeconds = 5)
        val session = async(kotlinx.coroutines.Dispatchers.IO) {
            connection.run(
                ticket,
                onSubscribed = { subscribed.complete(Unit) },
                onSignal = { if (++signals == 3) gotThree.complete(Unit) },
            )
        }

        withTimeout(10_000) { subscribed.await() }
        publish("$prefix/devices/d-2/signals", 2) // another device's topic
        publish(own, 3)
        withTimeout(10_000) { gotThree.await() }
        // Long enough for a stray delivery and for a keepalive round trip.
        kotlinx.coroutines.delay(6_000)
        session.cancel()

        assertThat(signals).isEqualTo(3)
    }
}
