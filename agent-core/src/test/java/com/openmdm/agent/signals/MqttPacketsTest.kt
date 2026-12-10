package com.openmdm.agent.signals

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class MqttPacketsTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `CONNECT with a token sends an empty username and the token as password`() {
        val packet = MqttPackets.connect(clientId = "c1", keepAliveSeconds = 240, password = "tk")

        assertThat(packet).isEqualTo(
            bytes(
                0x10, 20, // CONNECT, remaining length
                0, 4, 'M'.code, 'Q'.code, 'T'.code, 'T'.code, 4, // protocol name, level 4
                0xC2, // username + password + clean session
                0, 240, // keepalive
                0, 2, 'c'.code, '1'.code, // client id
                0, 0, // empty username
                0, 2, 't'.code, 'k'.code, // password
            ),
        )
    }

    @Test
    fun `CONNECT without credentials sets only clean session`() {
        val packet = MqttPackets.connect(clientId = "c", keepAliveSeconds = 60)

        assertThat(packet[9].toInt() and 0xFF).isEqualTo(0x02)
        assertThat(packet).hasLength(2 + 10 + 3)
    }

    @Test
    fun `SUBSCRIBE carries the packet id and each topic with its QoS`() {
        val packet = MqttPackets.subscribe(packetId = 7, topics = listOf("a/b", "c"))

        assertThat(packet).isEqualTo(
            bytes(0x82, 12, 0, 7, 0, 3, 'a'.code, '/'.code, 'b'.code, 0, 0, 1, 'c'.code, 0),
        )
    }

    @Test
    fun `remaining length uses more than one byte past 127`() {
        val packet = MqttPackets.packet(0x30, ByteArray(200))

        assertThat(packet.copyOfRange(0, 3)).isEqualTo(bytes(0x30, 0xC8, 0x01))
        assertThat(packet).hasLength(203)
    }

    @Test
    fun `PUBACK and the fixed packets`() {
        assertThat(MqttPackets.puback(0x1234)).isEqualTo(bytes(0x40, 2, 0x12, 0x34))
        assertThat(MqttPackets.PINGREQ).isEqualTo(bytes(0xC0, 0))
        assertThat(MqttPackets.DISCONNECT).isEqualTo(bytes(0xE0, 0))
    }

    @Test
    fun `refuses arguments MQTT cannot carry`() {
        assertThrows(IllegalArgumentException::class.java) { MqttPackets.subscribe(1, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { MqttPackets.subscribe(0, listOf("t")) }
        assertThrows(IllegalArgumentException::class.java) { MqttPackets.connect("c", 70_000) }
    }

    private fun publish(topic: String, payload: String, qos: Int = 0, packetId: Int = 0): ByteArray {
        val t = topic.toByteArray()
        val body = mutableListOf<Byte>()
        body += (t.size shr 8).toByte(); body += t.size.toByte(); body += t.toList()
        if (qos > 0) { body += (packetId shr 8).toByte(); body += packetId.toByte() }
        body += payload.toByteArray().toList()
        return MqttPackets.packet(0x30 or (qos shl 1), body.toByteArray())
    }

    @Test
    fun `reads CONNACK, SUBACK, PINGRESP and PUBLISH`() {
        val reader = MqttFrameReader()

        val packets = reader.feed(
            bytes(0x20, 2, 1, 0) + bytes(0x90, 4, 0, 1, 0, 0x80) + bytes(0xD0, 0) +
                publish("d/1/signals", """{"type":"sync"}""", qos = 1, packetId = 9),
        )

        assertThat(packets).hasSize(4)
        assertThat(packets[0]).isEqualTo(MqttPacket.ConnAck(sessionPresent = true, returnCode = 0))
        assertThat(packets[1]).isEqualTo(MqttPacket.SubAck(packetId = 1, granted = listOf(0, 0x80)))
        assertThat(packets[2]).isEqualTo(MqttPacket.PingResp)
        val p = packets[3] as MqttPacket.Publish
        assertThat(p.topic).isEqualTo("d/1/signals")
        assertThat(p.qos).isEqualTo(1)
        assertThat(p.packetId).isEqualTo(9)
        assertThat(String(p.payload)).isEqualTo("""{"type":"sync"}""")
    }

    @Test
    fun `reassembles a packet split across frames, byte by byte`() {
        val reader = MqttFrameReader()
        val whole = publish("t", "x".repeat(300))

        val packets = whole.flatMap { reader.feed(byteArrayOf(it)) }

        assertThat(packets).hasSize(1)
        assertThat((packets[0] as MqttPacket.Publish).payload).hasLength(300)
    }

    @Test
    fun `reports a packet type it does not use as Other`() {
        assertThat(MqttFrameReader().feed(bytes(0xB0, 2, 0, 1))).containsExactly(MqttPacket.Other(11))
    }

    @Test
    fun `rejects a malformed remaining length and an oversized packet`() {
        assertThrows(MqttProtocolException::class.java) {
            MqttFrameReader().feed(bytes(0x30, 0xFF, 0xFF, 0xFF, 0xFF, 0x01))
        }
        assertThrows(MqttProtocolException::class.java) {
            MqttFrameReader(maxPacketBytes = 10).feed(bytes(0x30, 11))
        }
    }

    @Test
    fun `rejects a PUBLISH whose topic overruns it`() {
        assertThrows(MqttProtocolException::class.java) {
            MqttFrameReader().feed(bytes(0x30, 3, 0, 9, 'a'.code))
        }
    }
}
