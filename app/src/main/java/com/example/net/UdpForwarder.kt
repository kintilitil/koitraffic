package com.example.net

import android.net.VpnService
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector

/**
 * Forwards outbound UDP packets (most importantly DNS queries to 8.8.8.8:53)
 * through protected DatagramChannels and injects UDP responses back into the TUN.
 *
 * Why forward UDP DNS explicitly instead of letting the system bypass VPN?
 * Because Android's VpnService routes 0.0.0.0/0 and sets addDnsServer("8.8.8.8"),
 * so DNS queries from the game and other apps enter the TUN interface as UDP/53 packets.
 * Protecting each outbound DatagramChannel with VpnService.protect() sends those
 * queries out over the physical network without looping back into the TUN.
 */
class UdpForwarder(
    private val vpnService: VpnService,
    private val selector: Selector,
    private val writeToTun: (ByteArray) -> Unit
) {
    data class UdpKey(
        val clientIp: Int,
        val clientPort: Int,
        val serverIp: Int,
        val serverPort: Int
    )

    class UdpSession(
        val key: UdpKey,
        val channel: DatagramChannel,
        var selectionKey: SelectionKey?,
        var lastActivityMs: Long
    )

    private val sessions = HashMap<UdpKey, UdpSession>()
    private val readBuffer = ByteBuffer.allocate(4096)

    fun handleOutboundPacket(pkt: PacketParser.UdpPacket, nowMs: Long) {
        val key = UdpKey(pkt.srcIp, pkt.srcPort, pkt.dstIp, pkt.dstPort)
        var session = sessions[key]
        if (session == null) {
            session = openSession(key, nowMs) ?: return
            sessions[key] = session
        }

        session.lastActivityMs = nowMs
        try {
            session.channel.write(ByteBuffer.wrap(pkt.payload))
        } catch (_: IOException) {
            closeSession(key)
        }
    }

    private fun openSession(key: UdpKey, nowMs: Long): UdpSession? {
        return try {
            val channel = DatagramChannel.open()
            channel.configureBlocking(false)
            // CRITICAL: Bypass the VPN interface so DNS/UDP traffic does not loop infinitely.
            if (!vpnService.protect(channel.socket())) {
                channel.close()
                return null
            }
            val remote = InetSocketAddress(PacketParser.ipIntToInetAddress(key.serverIp), key.serverPort)
            channel.connect(remote)

            val session = UdpSession(key, channel, null, nowMs)
            val selKey = channel.register(selector, SelectionKey.OP_READ, session)
            session.selectionKey = selKey
            session
        } catch (_: IOException) {
            null
        }
    }

    fun handleReadable(session: UdpSession, nowMs: Long) {
        readBuffer.clear()
        val bytesRead = try {
            session.channel.read(readBuffer)
        } catch (_: IOException) {
            closeSession(session.key)
            return
        }

        if (bytesRead <= 0) return

        session.lastActivityMs = nowMs
        val payload = ByteArray(bytesRead)
        readBuffer.flip()
        readBuffer.get(payload)

        val responsePacket = PacketParser.buildIpv4UdpPacket(
            srcIp = session.key.serverIp,
            dstIp = session.key.clientIp,
            srcPort = session.key.serverPort,
            dstPort = session.key.clientPort,
            payload = payload
        )
        writeToTun(responsePacket)

        // DNS queries are single request/response; close shortly after or let idle sweep clean up
        if (session.key.serverPort == 53) {
            closeSession(session.key)
        }
    }

    fun sweepIdle(nowMs: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val timeoutMs = if (entry.key.serverPort == 53) 10_000L else 30_000L
            if (nowMs - entry.value.lastActivityMs > timeoutMs) {
                closeResources(entry.value)
                iterator.remove()
            }
        }
    }

    fun closeAll() {
        for (session in sessions.values) {
            closeResources(session)
        }
        sessions.clear()
    }

    private fun closeSession(key: UdpKey) {
        val removed = sessions.remove(key) ?: return
        closeResources(removed)
    }

    private fun closeResources(session: UdpSession) {
        try {
            session.selectionKey?.cancel()
        } catch (_: Exception) {
        }
        try {
            session.channel.close()
        } catch (_: Exception) {
        }
    }
}
