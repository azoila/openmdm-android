package com.openmdm.agent.signals

import java.io.ByteArrayOutputStream

/**
 * The slice of MQTT 3.1.1 a subscribe-only client needs.
 *
 * The agent only listens on its own signal topic: it sends CONNECT,
 * SUBSCRIBE, PINGREQ, PUBACK and DISCONNECT, and reads CONNACK, SUBACK,
 * PUBLISH and PINGRESP. Everything else the broker might send is read and
 * ignored. Kept free of Android and network types so it is tested on the JVM.
 */
internal object MqttPackets {

    private const val CONNECT = 0x10
    private const val SUBSCRIBE = 0x82 // type 8, reserved flags 0010
    private const val PUBACK = 0x40

    val PINGREQ: ByteArray = byteArrayOf(0xC0.toByte(), 0)
    val DISCONNECT: ByteArray = byteArrayOf(0xE0.toByte(), 0)

    /**
     * CONNECT with a clean session. A password needs a username in 3.1.1, so
     * a password with no username sends an empty one, which is what an AWS IoT
     * custom authorizer expects next to the token.
     */
    fun connect(
        clientId: String,
        keepAliveSeconds: Int,
        username: String? = null,
        password: String? = null,
    ): ByteArray {
        require(keepAliveSeconds in 0..0xFFFF) { "keepAliveSeconds out of range: $keepAliveSeconds" }
        val user = username ?: if (password != null) "" else null
        var flags = 0x02 // clean session
        if (user != null) flags = flags or 0x80
        if (password != null) flags = flags or 0x40
        val body = ByteArrayOutputStream().apply {
            writeString("MQTT")
            write(0x04) // protocol level 4 = 3.1.1
            write(flags)
            writeShort(keepAliveSeconds)
            writeString(clientId)
            user?.let { writeString(it) }
            password?.let { writeBinary(it.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        return packet(CONNECT, body)
    }

    fun subscribe(packetId: Int, topics: List<String>, qos: Int = 0): ByteArray {
        require(topics.isNotEmpty()) { "SUBSCRIBE needs at least one topic" }
        require(packetId in 1..0xFFFF) { "packetId out of range: $packetId" }
        require(qos in 0..1) { "Only QoS 0 and 1 are supported" }
        val body = ByteArrayOutputStream().apply {
            writeShort(packetId)
            topics.forEach { topic ->
                writeString(topic)
                write(qos)
            }
        }.toByteArray()
        return packet(SUBSCRIBE, body)
    }

    fun puback(packetId: Int): ByteArray =
        packet(PUBACK, ByteArrayOutputStream().apply { writeShort(packetId) }.toByteArray())

    internal fun packet(header: Int, body: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(header)
            writeRemainingLength(body.size)
            write(body)
        }.toByteArray()

    private fun ByteArrayOutputStream.writeShort(value: Int) {
        write((value shr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeString(value: String) =
        writeBinary(value.toByteArray(Charsets.UTF_8))

    private fun ByteArrayOutputStream.writeBinary(value: ByteArray) {
        require(value.size <= 0xFFFF) { "MQTT string longer than 65535 bytes" }
        writeShort(value.size)
        write(value)
    }

    private fun ByteArrayOutputStream.writeRemainingLength(length: Int) {
        require(length in 0..MAX_REMAINING_LENGTH) { "MQTT packet too large: $length" }
        var value = length
        do {
            var byte = value % 128
            value /= 128
            if (value > 0) byte = byte or 0x80
            write(byte)
        } while (value > 0)
    }

    /** The protocol's own ceiling for the remaining-length field. */
    const val MAX_REMAINING_LENGTH = 268_435_455
}

/** A packet the broker sent. */
internal sealed interface MqttPacket {
    /** `returnCode` 0 is accepted; anything else is a refusal. */
    data class ConnAck(val sessionPresent: Boolean, val returnCode: Int) : MqttPacket

    /** One granted QoS per topic, in order; 0x80 is a refusal. */
    data class SubAck(val packetId: Int, val granted: List<Int>) : MqttPacket

    class Publish(
        val topic: String,
        val payload: ByteArray,
        val qos: Int,
        val packetId: Int?,
    ) : MqttPacket

    data object PingResp : MqttPacket

    /** A packet type this client has no use for. */
    data class Other(val type: Int) : MqttPacket
}

/** A broker sent bytes that are not MQTT, or more than we accept. */
internal class MqttProtocolException(message: String) : Exception(message)

/**
 * Reassembles packets from a byte stream. WebSocket frames need not align
 * with MQTT packets: one frame can carry several packets, and one packet
 * can arrive across several frames.
 */
internal class MqttFrameReader(private val maxPacketBytes: Int = 64 * 1024) {

    private var buffer = ByteArray(0)

    fun feed(bytes: ByteArray): List<MqttPacket> {
        buffer += bytes
        val packets = mutableListOf<MqttPacket>()
        while (true) {
            val packet = nextPacket() ?: break
            packets += packet
        }
        return packets
    }

    private fun nextPacket(): MqttPacket? {
        if (buffer.size < 2) return null
        var length = 0
        var multiplier = 1
        var index = 1
        while (true) {
            if (index >= buffer.size) return null
            if (index > 4) throw MqttProtocolException("malformed remaining length")
            val byte = buffer[index].toInt() and 0xFF
            length += (byte and 0x7F) * multiplier
            multiplier *= 128
            index++
            if (byte and 0x80 == 0) break
        }
        if (length > maxPacketBytes) throw MqttProtocolException("packet of $length bytes exceeds $maxPacketBytes")
        if (buffer.size < index + length) return null
        val header = buffer[0].toInt() and 0xFF
        val body = buffer.copyOfRange(index, index + length)
        buffer = buffer.copyOfRange(index + length, buffer.size)
        return decode(header, body)
    }

    private fun decode(header: Int, body: ByteArray): MqttPacket {
        return when (header shr 4) {
            2 -> {
                if (body.size != 2) throw MqttProtocolException("CONNACK of ${body.size} bytes")
                MqttPacket.ConnAck(
                    sessionPresent = body[0].toInt() and 0x01 == 1,
                    returnCode = body[1].toInt() and 0xFF,
                )
            }
            3 -> decodePublish(header, body)
            9 -> {
                if (body.size < 3) throw MqttProtocolException("SUBACK of ${body.size} bytes")
                MqttPacket.SubAck(
                    packetId = body.u16(0),
                    granted = (2 until body.size).map { body[it].toInt() and 0xFF },
                )
            }
            13 -> MqttPacket.PingResp
            else -> MqttPacket.Other(header shr 4)
        }
    }

    private fun decodePublish(header: Int, body: ByteArray): MqttPacket.Publish {
        val qos = (header shr 1) and 0x03
        if (qos == 3) throw MqttProtocolException("PUBLISH with QoS 3")
        if (body.size < 2) throw MqttProtocolException("PUBLISH without a topic")
        val topicLength = body.u16(0)
        var offset = 2 + topicLength
        if (body.size < offset) throw MqttProtocolException("PUBLISH topic overruns the packet")
        val topic = String(body, 2, topicLength, Charsets.UTF_8)
        var packetId: Int? = null
        if (qos > 0) {
            if (body.size < offset + 2) throw MqttProtocolException("PUBLISH without a packet id")
            packetId = body.u16(offset)
            offset += 2
        }
        return MqttPacket.Publish(topic, body.copyOfRange(offset, body.size), qos, packetId)
    }

    private fun ByteArray.u16(at: Int): Int =
        ((this[at].toInt() and 0xFF) shl 8) or (this[at + 1].toInt() and 0xFF)
}
