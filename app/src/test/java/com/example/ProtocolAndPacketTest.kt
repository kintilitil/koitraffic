package com.example

import com.example.log.TrafficLogger
import com.example.model.Direction
import com.example.net.PacketParser
import com.example.protocol.GameMessageSplitter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.regex.Pattern

class ProtocolAndPacketTest {

    private val pythonLogRegex = Pattern.compile("^\\[(.+?)\\]\\[(C->S|S->C)\\] type : (-?\\d+), msg:(.*)$")

    @Test
    fun `packet parser builds and parses IPv4 TCP packet accurately`() {
        val srcIp = PacketParser.ipStringToIntOrNull("54.151.177.35")!!
        val dstIp = PacketParser.ipStringToIntOrNull("10.0.0.2")!!
        val payload = byteArrayOf(0xD8.toByte(), 0x00, 0x00)

        val raw = PacketParser.buildIpv4TcpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 19129,
            dstPort = 45000,
            seqNum = 0x12345678L,
            ackNum = 0x00000002L,
            flags = PacketParser.TCP_PSH or PacketParser.TCP_ACK,
            window = 65535,
            payload = payload
        )

        val parsed = PacketParser.parse(raw, raw.size) as? PacketParser.TcpPacket
        assertNotNull(parsed)
        assertEquals(srcIp, parsed!!.srcIp)
        assertEquals(dstIp, parsed.dstIp)
        assertEquals(19129, parsed.srcPort)
        assertEquals(45000, parsed.dstPort)
        assertEquals(0x12345678L, parsed.seqNum)
        assertEquals(0x00000002L, parsed.ackNum)
        assertEquals(PacketParser.TCP_PSH or PacketParser.TCP_ACK, parsed.flags)
        assertArrayEquals(payload, parsed.payload)
    }

    @Test
    fun `packet parser builds and parses IPv4 UDP DNS packet accurately`() {
        val srcIp = PacketParser.ipStringToIntOrNull("8.8.8.8")!!
        val dstIp = PacketParser.ipStringToIntOrNull("10.0.0.2")!!
        val dnsPayload = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01)

        val raw = PacketParser.buildIpv4UdpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 53,
            dstPort = 51234,
            payload = dnsPayload
        )

        val parsed = PacketParser.parse(raw, raw.size) as? PacketParser.UdpPacket
        assertNotNull(parsed)
        assertEquals(53, parsed!!.srcPort)
        assertEquals(51234, parsed.dstPort)
        assertArrayEquals(dnsPayload, parsed.payload)
    }

    @Test
    fun `game message splitter decodes INIT handshake, rolling XOR stream, and LOGIN_OPTION`() {
        val decodedMessages = mutableListOf<GameMessageSplitter.DecodedGameMessage>()
        val splitter = GameMessageSplitter { decodedMessages.add(it) }

        // 1. C->S raw INIT (-40 = 0xD8, len = 0)
        splitter.onClientToServerBytes(byteArrayOf((-40).toByte(), 0x00, 0x00))

        // 2. S->C raw INIT (-40 = 0xD8, len = 2, payload = 0x01 0x3E)
        splitter.onServerToClientBytes(byteArrayOf((-40).toByte(), 0x00, 0x02, 0x01, 0x3E))

        val key = byteArrayOf(0x3E)

        // 3. C->S XORed LOGIN (opcode 1, payload "user") split across two chunks
        val loginPayload = "user".toByteArray(Charsets.UTF_8)
        val rawLoginFrame = byteArrayOf(1, 0, loginPayload.size.toByte()) + loginPayload
        val wireLogin = xorWithKey(rawLoginFrame, key)
        splitter.onClientToServerBytes(wireLogin.copyOfRange(0, 2))
        splitter.onClientToServerBytes(wireLogin.copyOfRange(2, wireLogin.size))

        // 4. S->C XORed LOGIN_OPTION (opcode 13, count=1, id=1011837, name="hdekli", 3 part bytes, level=2)
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(1) // count
        dos.writeInt(1011837)
        dos.writeUTF("hdekli")
        dos.writeByte(3) // 3 appearance bytes
        dos.writeByte(1)
        dos.writeByte(2)
        dos.writeByte(3)
        dos.writeShort(2) // level 2
        dos.flush()
        val loginOptionPayload = baos.toByteArray()
        val rawLoginOptionFrame = byteArrayOf(
            13,
            ((loginOptionPayload.size ushr 8) and 0xFF).toByte(),
            (loginOptionPayload.size and 0xFF).toByte()
        ) + loginOptionPayload
        splitter.onServerToClientBytes(xorWithKey(rawLoginOptionFrame, key))

        // 5. Verify continuous rolling key with multi-byte key behavior & unknown opcode (99)
        val unknownRaw = byteArrayOf(99, 0x00, 0x01, 0xAA.toByte())
        splitter.onClientToServerBytes(xorWithKey(unknownRaw, key))

        assertEquals(5, decodedMessages.size)

        // Verify INIT C->S
        val m0 = decodedMessages[0]
        assertEquals((-40).toByte(), m0.opcode)
        assertEquals(0, m0.payload.size)
        assertEquals("[INIT]", m0.label)
        val (l0a, l0b) = TrafficLogger.formatLogPair(
            "Sat Nov 21 14:15:55 WIB 2026",
            m0.direction,
            m0.opcode,
            m0.payload,
            m0.label
        )
        assertEquals("[Sat Nov 21 14:15:55 WIB 2026][C->S] type : -40, msg:", l0a)
        assertEquals("[Sat Nov 21 14:15:55 WIB 2026][C->S] [INIT]", l0b)
        assertTrue(pythonLogRegex.matcher(l0a).matches())

        // Verify INIT S->C
        val m1 = decodedMessages[1]
        assertEquals((-40).toByte(), m1.opcode)
        assertEquals("[INIT][SET_KEY:62]", m1.label)
        val (l1a, l1b) = TrafficLogger.formatLogPair(
            "Sat Nov 21 14:15:55 WIB 2026",
            m1.direction,
            m1.opcode,
            m1.payload,
            m1.label
        )
        assertEquals("[Sat Nov 21 14:15:55 WIB 2026][S->C] type : -40, msg: 01 3e", l1a)
        assertEquals("[Sat Nov 21 14:15:55 WIB 2026][S->C] [INIT][SET_KEY:62]", l1b)
        assertTrue(pythonLogRegex.matcher(l1a).matches())

        // Verify LOGIN C->S
        val m2 = decodedMessages[2]
        assertEquals(1.toByte(), m2.opcode)
        assertArrayEquals(loginPayload, m2.payload)
        assertEquals("[LOGIN]", m2.label)

        // Verify LOGIN_OPTION S->C
        val m3 = decodedMessages[3]
        assertEquals(13.toByte(), m3.opcode)
        assertEquals("[LOGIN_OPTION][ID:1011837][NAME:hdekli][LEVEL:2]", m3.label)

        // Verify unknown opcode
        val m4 = decodedMessages[4]
        assertEquals(99.toByte(), m4.opcode)
        assertEquals("[undefined_99]", m4.label)
    }

    private fun xorWithKey(input: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        for (i in input.indices) {
            out[i] = (input[i].toInt() xor (key[i % key.size].toInt() and 0xFF)).toByte()
        }
        return out
    }
}
