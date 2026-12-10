package com.example.net

import java.net.InetAddress

/**
 * Parses raw IPv4 packets read from the Android TUN interface and constructs
 * valid IPv4 + TCP / UDP packets (with RFC 1071 checksums) to write back.
 */
object PacketParser {

    const val PROTOCOL_TCP = 6
    const val PROTOCOL_UDP = 17

    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    sealed class ParsedPacket {
        abstract val srcIp: Int
        abstract val dstIp: Int
        abstract val srcPort: Int
        abstract val dstPort: Int
    }

    data class TcpPacket(
        override val srcIp: Int,
        override val dstIp: Int,
        override val srcPort: Int,
        override val dstPort: Int,
        val seqNum: Long,
        val ackNum: Long,
        val flags: Int,
        val window: Int,
        val payload: ByteArray
    ) : ParsedPacket() {
        val isFin: Boolean get() = (flags and TCP_FIN) != 0
        val isSyn: Boolean get() = (flags and TCP_SYN) != 0
        val isRst: Boolean get() = (flags and TCP_RST) != 0
        val isAck: Boolean get() = (flags and TCP_ACK) != 0
    }

    data class UdpPacket(
        override val srcIp: Int,
        override val dstIp: Int,
        override val srcPort: Int,
        override val dstPort: Int,
        val payload: ByteArray
    ) : ParsedPacket()

    fun parse(buffer: ByteArray, length: Int): ParsedPacket? {
        if (length < 20) return null

        val version = (buffer[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null // Ignore IPv6 or malformed headers

        val ihl = (buffer[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > length) return null

        val totalLength = readUInt16(buffer, 2)
        val packetLen = minOf(length, totalLength)
        if (packetLen < ihl) return null

        val protocol = buffer[9].toInt() and 0xFF
        val srcIp = readInt32(buffer, 12)
        val dstIp = readInt32(buffer, 16)

        return when (protocol) {
            PROTOCOL_TCP -> parseTcp(buffer, ihl, packetLen, srcIp, dstIp)
            PROTOCOL_UDP -> parseUdp(buffer, ihl, packetLen, srcIp, dstIp)
            else -> null
        }
    }

    private fun parseTcp(
        buffer: ByteArray,
        ipHeaderLen: Int,
        packetLen: Int,
        srcIp: Int,
        dstIp: Int
    ): TcpPacket? {
        if (packetLen < ipHeaderLen + 20) return null

        val srcPort = readUInt16(buffer, ipHeaderLen)
        val dstPort = readUInt16(buffer, ipHeaderLen + 2)
        val seqNum = readUInt32(buffer, ipHeaderLen + 4)
        val ackNum = readUInt32(buffer, ipHeaderLen + 8)
        val dataOffset = ((buffer[ipHeaderLen + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset < 20 || ipHeaderLen + dataOffset > packetLen) return null

        val flags = buffer[ipHeaderLen + 13].toInt() and 0xFF
        val window = readUInt16(buffer, ipHeaderLen + 14)

        val payloadOffset = ipHeaderLen + dataOffset
        val payloadLen = (packetLen - payloadOffset).coerceAtLeast(0)
        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(payloadOffset, payloadOffset + payloadLen)
        } else {
            ByteArray(0)
        }

        return TcpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = srcPort,
            dstPort = dstPort,
            seqNum = seqNum,
            ackNum = ackNum,
            flags = flags,
            window = window,
            payload = payload
        )
    }

    private fun parseUdp(
        buffer: ByteArray,
        ipHeaderLen: Int,
        packetLen: Int,
        srcIp: Int,
        dstIp: Int
    ): UdpPacket? {
        if (packetLen < ipHeaderLen + 8) return null

        val srcPort = readUInt16(buffer, ipHeaderLen)
        val dstPort = readUInt16(buffer, ipHeaderLen + 2)
        val udpLen = readUInt16(buffer, ipHeaderLen + 4)
        val payloadOffset = ipHeaderLen + 8
        val available = (packetLen - payloadOffset).coerceAtLeast(0)
        val declaredPayload = (udpLen - 8).coerceAtLeast(0)
        val payloadLen = minOf(available, declaredPayload)

        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(payloadOffset, payloadOffset + payloadLen)
        } else {
            ByteArray(0)
        }

        return UdpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = srcPort,
            dstPort = dstPort,
            payload = payload
        )
    }

    /**
     * Builds a complete IPv4 + TCP packet ready to write to the TUN file descriptor.
     * Optionally includes a 4-byte MSS TCP option on SYN/SYN-ACK packets.
     */
    fun buildIpv4TcpPacket(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        window: Int = 65535,
        payload: ByteArray = ByteArray(0),
        mss: Int? = null
    ): ByteArray {
        val ipHeaderLen = 20
        val tcpOptionsLen = if (mss != null) 4 else 0
        val tcpHeaderLen = 20 + tcpOptionsLen
        val totalLen = ipHeaderLen + tcpHeaderLen + payload.size
        val pkt = ByteArray(totalLen)

        // IPv4 Header
        pkt[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        pkt[1] = 0x00
        writeUInt16(pkt, 2, totalLen)
        writeUInt16(pkt, 4, 0) // Identification
        pkt[6] = 0x40.toByte() // Don't fragment
        pkt[7] = 0x00
        pkt[8] = 64.toByte() // TTL
        pkt[9] = PROTOCOL_TCP.toByte()
        // Checksum at 10..11 filled below
        writeInt32(pkt, 12, srcIp)
        writeInt32(pkt, 16, dstIp)
        val ipChecksum = computeChecksum(pkt, 0, ipHeaderLen)
        writeUInt16(pkt, 10, ipChecksum)

        // TCP Header
        val tcpOffset = ipHeaderLen
        writeUInt16(pkt, tcpOffset, srcPort)
        writeUInt16(pkt, tcpOffset + 2, dstPort)
        writeUInt32(pkt, tcpOffset + 4, seqNum)
        writeUInt32(pkt, tcpOffset + 8, ackNum)
        pkt[tcpOffset + 12] = (((tcpHeaderLen / 4) and 0x0F) shl 4).toByte()
        pkt[tcpOffset + 13] = (flags and 0xFF).toByte()
        writeUInt16(pkt, tcpOffset + 14, window.coerceIn(0, 65535))
        // Checksum at tcpOffset + 16..17 filled below
        writeUInt16(pkt, tcpOffset + 18, 0) // Urgent pointer

        if (mss != null) {
            pkt[tcpOffset + 20] = 0x02 // Kind: MSS
            pkt[tcpOffset + 21] = 0x04 // Length: 4
            writeUInt16(pkt, tcpOffset + 22, mss)
        }

        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, pkt, ipHeaderLen + tcpHeaderLen, payload.size)
        }

        val tcpLength = tcpHeaderLen + payload.size
        val tcpChecksum = computeTransportChecksum(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = PROTOCOL_TCP,
            transportData = pkt,
            transportOffset = tcpOffset,
            transportLength = tcpLength
        )
        writeUInt16(pkt, tcpOffset + 16, tcpChecksum)

        return pkt
    }

    /**
     * Builds a complete IPv4 + UDP packet ready to write to the TUN file descriptor.
     */
    fun buildIpv4UdpPacket(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val ipHeaderLen = 20
        val udpLen = 8 + payload.size
        val totalLen = ipHeaderLen + udpLen
        val pkt = ByteArray(totalLen)

        // IPv4 Header
        pkt[0] = 0x45.toByte()
        pkt[1] = 0x00
        writeUInt16(pkt, 2, totalLen)
        writeUInt16(pkt, 4, 0)
        pkt[6] = 0x40.toByte()
        pkt[7] = 0x00
        pkt[8] = 64.toByte()
        pkt[9] = PROTOCOL_UDP.toByte()
        writeInt32(pkt, 12, srcIp)
        writeInt32(pkt, 16, dstIp)
        val ipChecksum = computeChecksum(pkt, 0, ipHeaderLen)
        writeUInt16(pkt, 10, ipChecksum)

        // UDP Header
        val udpOffset = ipHeaderLen
        writeUInt16(pkt, udpOffset, srcPort)
        writeUInt16(pkt, udpOffset + 2, dstPort)
        writeUInt16(pkt, udpOffset + 4, udpLen)
        // Checksum at udpOffset + 6..7 filled below

        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, pkt, udpOffset + 8, payload.size)
        }

        val udpChecksum = computeTransportChecksum(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = PROTOCOL_UDP,
            transportData = pkt,
            transportOffset = udpOffset,
            transportLength = udpLen
        )
        writeUInt16(pkt, udpOffset + 6, if (udpChecksum == 0) 0xFFFF else udpChecksum)

        return pkt
    }

    private fun computeChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = sum16BitWords(data, offset, length)
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv().toInt()) and 0xFFFF
    }

    private fun computeTransportChecksum(
        srcIp: Int,
        dstIp: Int,
        protocol: Int,
        transportData: ByteArray,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        var sum = 0L
        // IPv4 pseudo-header
        sum += ((srcIp ushr 16) and 0xFFFF).toLong()
        sum += (srcIp and 0xFFFF).toLong()
        sum += ((dstIp ushr 16) and 0xFFFF).toLong()
        sum += (dstIp and 0xFFFF).toLong()
        sum += (protocol and 0xFF).toLong()
        sum += (transportLength and 0xFFFF).toLong()

        sum += sum16BitWords(transportData, transportOffset, transportLength)

        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv().toInt()) and 0xFFFF
    }

    private fun sum16BitWords(data: ByteArray, offset: Int, length: Int): Long {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word.toLong()
            i += 2
        }
        if (i < end) {
            val word = (data[i].toInt() and 0xFF) shl 8
            sum += word.toLong()
        }
        return sum
    }

    fun ipIntToInetAddress(ip: Int): InetAddress {
        val bytes = byteArrayOf(
            ((ip ushr 24) and 0xFF).toByte(),
            ((ip ushr 16) and 0xFF).toByte(),
            ((ip ushr 8) and 0xFF).toByte(),
            (ip and 0xFF).toByte()
        )
        return InetAddress.getByAddress(bytes)
    }

    fun ipIntToString(ip: Int): String {
        return "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"
    }

    fun ipStringToIntOrNull(ip: String): Int? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var result = 0
        for (part in parts) {
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            result = (result shl 8) or value
        }
        return result
    }

    private fun readUInt16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun readInt32(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    private fun readUInt32(buf: ByteArray, offset: Int): Long {
        return readInt32(buf, offset).toLong() and 0xFFFFFFFFL
    }

    private fun writeUInt16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeInt32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeUInt32(buf: ByteArray, offset: Int, value: Long) {
        writeInt32(buf, offset, value.toInt())
    }
}
