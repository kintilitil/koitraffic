package com.example.net

import android.net.VpnService
import com.example.log.TrafficLogger
import com.example.model.AppSettings
import com.example.protocol.GameMessageSplitter
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Full userspace TCP/UDP forwarder backed by a single non-blocking NIO Selector.
 *
 * All TCP connections from the phone (game and non-game) are terminated at the
 * TUN interface in userspace, proxied out through real SocketChannels protected via
 * VpnService.protect(), and reassembled in both directions. Only flows matching the
 * configured game server (or all TCP flows when the filter is OFF) are fed into
 * GameMessageSplitter and TrafficLogger.
 */
class TcpForwarder(
    private val vpnService: VpnService,
    private val settings: AppSettings,
    private val logger: TrafficLogger,
    private val writeToTun: (ByteArray) -> Unit
) {
    private data class TcpKey(
        val clientIp: Int,
        val clientPort: Int,
        val serverIp: Int,
        val serverPort: Int
    )

    private enum class TcpState {
        CONNECTING,
        SYN_ACK_SENT,
        ESTABLISHED,
        CLIENT_FIN_WAIT,
        SERVER_FIN_SENT,
        CLOSING
    }

    private class UnackedSegment(
        val seq: Long,
        val flags: Int,
        val payload: ByteArray,
        val endSeq: Long,
        var lastSentMs: Long,
        var retryCount: Int = 0
    )

    private inner class TcpConnection(
        val key: TcpKey,
        val channel: SocketChannel,
        val clientInitialSeq: Long,
        var clientNextExpectedSeq: Long,
        var serverSeq: Long,
        var clientWindow: Int,
        var state: TcpState,
        val splitter: GameMessageSplitter?,
        var lastActivityMs: Long
    ) {
        var selectionKey: SelectionKey? = null
        val outboundQueue = ArrayDeque<ByteBuffer>()
        val clientOooBuffer = TreeMap<Long, ByteArray>()
        val unackedFromServer = ArrayDeque<UnackedSegment>()
        var unackedBytes = 0
        var clientFinReceived = false
        var serverFinSent = false
        var shutdownOutputAfterDrain = false
    }

    private val selector: Selector = Selector.open()
    private val udpForwarder = UdpForwarder(vpnService, selector, writeToTun)
    private val inboundPackets = ConcurrentLinkedQueue<PacketParser.ParsedPacket>()
    private val connections = HashMap<TcpKey, TcpConnection>()
    private val running = AtomicBoolean(false)
    private var selectorThread: Thread? = null

    private val targetServerIpInt: Int? = PacketParser.ipStringToIntOrNull(settings.serverIp)
    private val readBuffer = ByteBuffer.allocate(MAX_SEGMENT_PAYLOAD)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        selectorThread = Thread({ runSelectorLoop() }, "TcpForwarderSelector").apply {
            start()
        }
    }

    fun enqueuePacket(packet: PacketParser.ParsedPacket) {
        if (!running.get()) return
        inboundPackets.offer(packet)
        selector.wakeup()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        selector.wakeup()
        try {
            selectorThread?.join(2000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        selectorThread = null
    }

    private fun runSelectorLoop() {
        var lastMaintenanceMs = System.currentTimeMillis()
        try {
            while (running.get()) {
                drainInboundPackets()

                selector.select(50L)
                val nowMs = System.currentTimeMillis()

                val selectedKeys = selector.selectedKeys().iterator()
                while (selectedKeys.hasNext()) {
                    val selKey = selectedKeys.next()
                    selectedKeys.remove()
                    if (!selKey.isValid) continue

                    when (val attachment = selKey.attachment()) {
                        is TcpConnection -> handleTcpSelection(attachment, selKey, nowMs)
                        is UdpForwarder.UdpSession -> {
                            if (selKey.isReadable) {
                                udpForwarder.handleReadable(attachment, nowMs)
                            }
                        }
                    }
                }

                if (nowMs - lastMaintenanceMs >= 200L) {
                    lastMaintenanceMs = nowMs
                    runPeriodicMaintenance(nowMs)
                }
            }
        } catch (_: Exception) {
        } finally {
            for (conn in connections.values) {
                closeConnectionResources(conn)
            }
            connections.clear()
            udpForwarder.closeAll()
            try {
                selector.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun drainInboundPackets() {
        val nowMs = System.currentTimeMillis()
        while (true) {
            val pkt = inboundPackets.poll() ?: break
            when (pkt) {
                is PacketParser.TcpPacket -> handleInboundTcp(pkt, nowMs)
                is PacketParser.UdpPacket -> udpForwarder.handleOutboundPacket(pkt, nowMs)
            }
        }
    }

    private fun handleTcpSelection(conn: TcpConnection, selKey: SelectionKey, nowMs: Long) {
        if (selKey.isValid && selKey.isConnectable) {
            handleSocketConnect(conn, selKey, nowMs)
        }
        if (selKey.isValid && selKey.isReadable) {
            handleSocketRead(conn, selKey, nowMs)
        }
        if (selKey.isValid && selKey.isWritable) {
            handleSocketWrite(conn, selKey, nowMs)
        }
    }

    private fun handleInboundTcp(pkt: PacketParser.TcpPacket, nowMs: Long) {
        val key = TcpKey(pkt.srcIp, pkt.srcPort, pkt.dstIp, pkt.dstPort)
        val existing = connections[key]

        if (pkt.isRst) {
            if (existing != null) {
                removeAndClose(existing)
            }
            return
        }

        if (pkt.isSyn && !pkt.isAck) {
            if (existing != null) {
                if ((existing.state == TcpState.CONNECTING || existing.state == TcpState.SYN_ACK_SENT) &&
                    pkt.seqNum == existing.clientInitialSeq
                ) {
                    // Duplicate SYN retransmission while handshake is in progress
                    if (existing.state == TcpState.SYN_ACK_SENT) {
                        val synAckSeq = (existing.serverSeq - 1) and 0xFFFFFFFFL
                        sendTcpControl(existing, synAckSeq, existing.clientNextExpectedSeq, PacketParser.TCP_SYN or PacketParser.TCP_ACK, MSS_SIZE)
                    }
                    return
                }
                removeAndClose(existing)
            }
            openNewTcpConnection(key, pkt, nowMs)
            return
        }

        val conn = existing ?: run {
            // Unknown connection receiving non-SYN (e.g., stale socket after VPN restart) -> send RST
            if (!pkt.isRst) {
                val rstSeq = if (pkt.isAck) pkt.ackNum else 0L
                val rstAck = (pkt.seqNum + pkt.payload.size + if (pkt.isFin) 1 else 0) and 0xFFFFFFFFL
                val rstPacket = PacketParser.buildIpv4TcpPacket(
                    srcIp = pkt.dstIp,
                    dstIp = pkt.srcIp,
                    srcPort = pkt.dstPort,
                    dstPort = pkt.srcPort,
                    seqNum = rstSeq,
                    ackNum = rstAck,
                    flags = PacketParser.TCP_RST or PacketParser.TCP_ACK
                )
                writeToTun(rstPacket)
            }
            return
        }

        conn.lastActivityMs = nowMs

        if (pkt.isAck) {
            processClientAck(conn, pkt)
        }

        if (pkt.payload.isNotEmpty() &&
            (conn.state == TcpState.ESTABLISHED || conn.state == TcpState.SERVER_FIN_SENT)
        ) {
            processClientPayload(conn, pkt)
        }

        if (pkt.isFin && !conn.clientFinReceived) {
            val finSeq = (pkt.seqNum + pkt.payload.size) and 0xFFFFFFFFL
            if (seqDiff(finSeq, conn.clientNextExpectedSeq) == 0L) {
                handleClientFin(conn)
            }
        }
    }

    private fun openNewTcpConnection(key: TcpKey, synPkt: PacketParser.TcpPacket, nowMs: Long) {
        val channel = try {
            SocketChannel.open()
        } catch (_: IOException) {
            sendImmediateRst(synPkt)
            return
        }

        try {
            channel.configureBlocking(false)
            channel.socket().tcpNoDelay = true
            channel.socket().keepAlive = true

            // CRITICAL: Protect the outbound socket from VPN routing. Without protect(),
            // packets sent by SocketChannel would match 0.0.0.0/0 and re-enter the TUN
            // interface, creating an infinite routing loop.
            if (!vpnService.protect(channel.socket())) {
                channel.close()
                sendImmediateRst(synPkt)
                return
            }

            val shouldLog = !settings.filterGameTrafficOnly ||
                (targetServerIpInt != null && key.serverIp == targetServerIpInt && key.serverPort == settings.serverPort)

            val splitter = if (shouldLog) {
                GameMessageSplitter { msg -> logger.logMessage(msg) }
            } else {
                null
            }

            val clientNextSeq = (synPkt.seqNum + 1) and 0xFFFFFFFFL
            val initialServerSeq = Random.nextLong(100_000L, 0x7FFF_FFFFL)
            val conn = TcpConnection(
                key = key,
                channel = channel,
                clientInitialSeq = synPkt.seqNum,
                clientNextExpectedSeq = clientNextSeq,
                serverSeq = initialServerSeq,
                clientWindow = synPkt.window.coerceAtLeast(16_384),
                state = TcpState.CONNECTING,
                splitter = splitter,
                lastActivityMs = nowMs
            )

            val remoteAddr = InetSocketAddress(PacketParser.ipIntToInetAddress(key.serverIp), key.serverPort)
            val connectedNow = channel.connect(remoteAddr)
            connections[key] = conn

            if (connectedNow) {
                val selKey = channel.register(selector, 0, conn)
                conn.selectionKey = selKey
                onOutboundConnected(conn, nowMs)
            } else {
                val selKey = channel.register(selector, SelectionKey.OP_CONNECT, conn)
                conn.selectionKey = selKey
            }
        } catch (_: Exception) {
            try {
                channel.close()
            } catch (_: Exception) {
            }
            connections.remove(key)
            sendImmediateRst(synPkt)
        }
    }

    private fun handleSocketConnect(conn: TcpConnection, selKey: SelectionKey, nowMs: Long) {
        try {
            if (conn.channel.finishConnect()) {
                selKey.interestOps(0)
                onOutboundConnected(conn, nowMs)
            }
        } catch (_: IOException) {
            sendRstToClient(conn)
            removeAndClose(conn)
        }
    }

    private fun onOutboundConnected(conn: TcpConnection, nowMs: Long) {
        conn.state = TcpState.SYN_ACK_SENT
        val synSeq = conn.serverSeq
        conn.serverSeq = (conn.serverSeq + 1) and 0xFFFFFFFFL

        val flags = PacketParser.TCP_SYN or PacketParser.TCP_ACK
        sendTcpControl(conn, synSeq, conn.clientNextExpectedSeq, flags, MSS_SIZE)
        conn.unackedFromServer.addLast(
            UnackedSegment(
                seq = synSeq,
                flags = flags,
                payload = ByteArray(0),
                endSeq = conn.serverSeq,
                lastSentMs = nowMs
            )
        )
    }

    private fun processClientAck(conn: TcpConnection, pkt: PacketParser.TcpPacket) {
        conn.clientWindow = pkt.window.coerceAtLeast(1024)

        while (conn.unackedFromServer.isNotEmpty()) {
            val head = conn.unackedFromServer.peekFirst() ?: break
            if (seqDiff(pkt.ackNum, head.endSeq) >= 0L) {
                conn.unackedFromServer.removeFirst()
                conn.unackedBytes = (conn.unackedBytes - head.payload.size).coerceAtLeast(0)
            } else {
                break
            }
        }

        if (conn.state == TcpState.SYN_ACK_SENT && seqDiff(pkt.ackNum, conn.serverSeq) >= 0L) {
            conn.state = TcpState.ESTABLISHED
            updateSocketInterestOps(conn, enableRead = true)
        } else if (conn.state == TcpState.ESTABLISHED || conn.state == TcpState.CLIENT_FIN_WAIT) {
            if (!conn.serverFinSent && conn.unackedBytes < MAX_IN_FLIGHT_BYTES) {
                updateSocketInterestOps(conn, enableRead = true)
            }
        } else if (conn.state == TcpState.SERVER_FIN_SENT || conn.state == TcpState.CLOSING) {
            if (conn.unackedFromServer.isEmpty() && conn.clientFinReceived) {
                removeAndClose(conn)
            }
        }
    }

    private fun processClientPayload(conn: TcpConnection, pkt: PacketParser.TcpPacket) {
        val diff = seqDiff(pkt.seqNum, conn.clientNextExpectedSeq)
        when {
            diff == 0L -> {
                deliverClientBytes(conn, pkt.payload)
                drainOutOfOrderBuffer(conn)
                sendTcpControl(conn, conn.serverSeq, conn.clientNextExpectedSeq, PacketParser.TCP_ACK)
            }
            diff < 0L -> {
                val overlap = (-diff).toInt()
                if (overlap < pkt.payload.size) {
                    val tail = pkt.payload.copyOfRange(overlap, pkt.payload.size)
                    deliverClientBytes(conn, tail)
                    drainOutOfOrderBuffer(conn)
                }
                // Ack current expected seq to stop peer retransmission
                sendTcpControl(conn, conn.serverSeq, conn.clientNextExpectedSeq, PacketParser.TCP_ACK)
            }
            diff in 1L..MAX_OOO_WINDOW_BYTES -> {
                if (conn.clientOooBuffer.size < MAX_OOO_SEGMENTS) {
                    conn.clientOooBuffer[pkt.seqNum] = pkt.payload
                }
                sendTcpControl(conn, conn.serverSeq, conn.clientNextExpectedSeq, PacketParser.TCP_ACK)
            }
        }
    }

    private fun deliverClientBytes(conn: TcpConnection, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        conn.outboundQueue.addLast(ByteBuffer.wrap(bytes))
        conn.clientNextExpectedSeq = (conn.clientNextExpectedSeq + bytes.size) and 0xFFFFFFFFL
        conn.splitter?.onClientToServerBytes(bytes)
        updateSocketInterestOps(conn, enableWrite = true)
    }

    private fun drainOutOfOrderBuffer(conn: TcpConnection) {
        while (conn.clientOooBuffer.isNotEmpty()) {
            val matchEntry = conn.clientOooBuffer.entries.firstOrNull { entry ->
                seqDiff(entry.key, conn.clientNextExpectedSeq) <= 0L
            } ?: break

            conn.clientOooBuffer.remove(matchEntry.key)
            val diff = seqDiff(matchEntry.key, conn.clientNextExpectedSeq)
            val data = matchEntry.value
            if (diff == 0L) {
                deliverClientBytes(conn, data)
            } else {
                val overlap = (-diff).toInt()
                if (overlap < data.size) {
                    deliverClientBytes(conn, data.copyOfRange(overlap, data.size))
                }
            }
        }
    }

    private fun handleClientFin(conn: TcpConnection) {
        conn.clientFinReceived = true
        conn.clientNextExpectedSeq = (conn.clientNextExpectedSeq + 1) and 0xFFFFFFFFL
        sendTcpControl(conn, conn.serverSeq, conn.clientNextExpectedSeq, PacketParser.TCP_ACK)

        if (conn.outboundQueue.isEmpty()) {
            try {
                conn.channel.shutdownOutput()
            } catch (_: Exception) {
            }
        } else {
            conn.shutdownOutputAfterDrain = true
        }

        conn.state = if (conn.serverFinSent) {
            TcpState.CLOSING
        } else {
            TcpState.CLIENT_FIN_WAIT
        }

        if (conn.state == TcpState.CLOSING && conn.unackedFromServer.isEmpty()) {
            removeAndClose(conn)
        }
    }

    private fun handleSocketRead(conn: TcpConnection, selKey: SelectionKey, nowMs: Long) {
        if (conn.unackedBytes >= minOf(conn.clientWindow, MAX_IN_FLIGHT_BYTES)) {
            updateSocketInterestOps(conn, enableRead = false)
            return
        }

        readBuffer.clear()
        val bytesRead = try {
            conn.channel.read(readBuffer)
        } catch (_: IOException) {
            sendRstToClient(conn)
            removeAndClose(conn)
            return
        }

        if (bytesRead == -1) {
            conn.serverFinSent = true
            updateSocketInterestOps(conn, enableRead = false)

            val finSeq = conn.serverSeq
            conn.serverSeq = (conn.serverSeq + 1) and 0xFFFFFFFFL
            val flags = PacketParser.TCP_FIN or PacketParser.TCP_ACK
            sendTcpControl(conn, finSeq, conn.clientNextExpectedSeq, flags)
            conn.unackedFromServer.addLast(
                UnackedSegment(
                    seq = finSeq,
                    flags = flags,
                    payload = ByteArray(0),
                    endSeq = conn.serverSeq,
                    lastSentMs = nowMs
                )
            )
            conn.state = if (conn.clientFinReceived) TcpState.CLOSING else TcpState.SERVER_FIN_SENT
            return
        }

        if (bytesRead > 0) {
            conn.lastActivityMs = nowMs
            val payload = ByteArray(bytesRead)
            readBuffer.flip()
            readBuffer.get(payload)

            conn.splitter?.onServerToClientBytes(payload)

            val segSeq = conn.serverSeq
            conn.serverSeq = (conn.serverSeq + bytesRead) and 0xFFFFFFFFL
            val flags = PacketParser.TCP_PSH or PacketParser.TCP_ACK
            val pktBytes = PacketParser.buildIpv4TcpPacket(
                srcIp = conn.key.serverIp,
                dstIp = conn.key.clientIp,
                srcPort = conn.key.serverPort,
                dstPort = conn.key.clientPort,
                seqNum = segSeq,
                ackNum = conn.clientNextExpectedSeq,
                flags = flags,
                window = 65535,
                payload = payload
            )
            writeToTun(pktBytes)

            conn.unackedFromServer.addLast(
                UnackedSegment(
                    seq = segSeq,
                    flags = flags,
                    payload = payload,
                    endSeq = conn.serverSeq,
                    lastSentMs = nowMs
                )
            )
            conn.unackedBytes += payload.size

            if (!selKey.isValid) return
            if (conn.unackedBytes >= minOf(conn.clientWindow, MAX_IN_FLIGHT_BYTES)) {
                updateSocketInterestOps(conn, enableRead = false)
            }
        }
    }

    private fun handleSocketWrite(conn: TcpConnection, selKey: SelectionKey, nowMs: Long) {
        conn.lastActivityMs = nowMs
        try {
            while (conn.outboundQueue.isNotEmpty()) {
                val buf = conn.outboundQueue.peekFirst() ?: break
                val written = conn.channel.write(buf)
                if (buf.hasRemaining()) {
                    if (written == 0) break
                } else {
                    conn.outboundQueue.removeFirst()
                }
            }
        } catch (_: IOException) {
            sendRstToClient(conn)
            removeAndClose(conn)
            return
        }

        if (conn.outboundQueue.isEmpty()) {
            if (selKey.isValid) {
                updateSocketInterestOps(conn, enableWrite = false)
            }
            if (conn.shutdownOutputAfterDrain) {
                conn.shutdownOutputAfterDrain = false
                try {
                    conn.channel.shutdownOutput()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun runPeriodicMaintenance(nowMs: Long) {
        val toClose = ArrayList<TcpConnection>()

        for (conn in connections.values) {
            // Check connect / closing timeouts
            val idleMs = nowMs - conn.lastActivityMs
            when (conn.state) {
                TcpState.CONNECTING -> if (idleMs > 15_000L) {
                    sendRstToClient(conn)
                    toClose.add(conn)
                    continue
                }
                TcpState.CLOSING -> if (idleMs > 5_000L) {
                    toClose.add(conn)
                    continue
                }
                TcpState.CLIENT_FIN_WAIT, TcpState.SERVER_FIN_SENT -> if (idleMs > 30_000L) {
                    toClose.add(conn)
                    continue
                }
                else -> if (idleMs > 600_000L) {
                    toClose.add(conn)
                    continue
                }
            }

            // Retransmit unacknowledged server->client segments if needed
            val head = conn.unackedFromServer.peekFirst()
            if (head != null) {
                val rtoMs = (400L shl minOf(head.retryCount, 4))
                if (nowMs - head.lastSentMs >= rtoMs) {
                    if (head.retryCount >= 6) {
                        sendRstToClient(conn)
                        toClose.add(conn)
                    } else {
                        head.retryCount++
                        head.lastSentMs = nowMs
                        val pkt = PacketParser.buildIpv4TcpPacket(
                            srcIp = conn.key.serverIp,
                            dstIp = conn.key.clientIp,
                            srcPort = conn.key.serverPort,
                            dstPort = conn.key.clientPort,
                            seqNum = head.seq,
                            ackNum = conn.clientNextExpectedSeq,
                            flags = head.flags,
                            window = 65535,
                            payload = head.payload,
                            mss = if ((head.flags and PacketParser.TCP_SYN) != 0) MSS_SIZE else null
                        )
                        writeToTun(pkt)
                    }
                }
            }
        }

        for (conn in toClose) {
            removeAndClose(conn)
        }

        udpForwarder.sweepIdle(nowMs)
    }

    private fun updateSocketInterestOps(
        conn: TcpConnection,
        enableRead: Boolean? = null,
        enableWrite: Boolean? = null
    ) {
        val selKey = conn.selectionKey ?: return
        if (!selKey.isValid) return
        var ops = selKey.interestOps()
        if (enableRead == true) ops = ops or SelectionKey.OP_READ
        if (enableRead == false) ops = ops and SelectionKey.OP_READ.inv()
        if (enableWrite == true) ops = ops or SelectionKey.OP_WRITE
        if (enableWrite == false) ops = ops and SelectionKey.OP_WRITE.inv()
        selKey.interestOps(ops)
    }

    private fun sendTcpControl(
        conn: TcpConnection,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        mss: Int? = null
    ) {
        val pkt = PacketParser.buildIpv4TcpPacket(
            srcIp = conn.key.serverIp,
            dstIp = conn.key.clientIp,
            srcPort = conn.key.serverPort,
            dstPort = conn.key.clientPort,
            seqNum = seqNum,
            ackNum = ackNum,
            flags = flags,
            window = 65535,
            mss = mss
        )
        writeToTun(pkt)
    }

    private fun sendRstToClient(conn: TcpConnection) {
        sendTcpControl(conn, conn.serverSeq, conn.clientNextExpectedSeq, PacketParser.TCP_RST or PacketParser.TCP_ACK)
    }

    private fun sendImmediateRst(pkt: PacketParser.TcpPacket) {
        val rst = PacketParser.buildIpv4TcpPacket(
            srcIp = pkt.dstIp,
            dstIp = pkt.srcIp,
            srcPort = pkt.dstPort,
            dstPort = pkt.srcPort,
            seqNum = 0L,
            ackNum = (pkt.seqNum + 1) and 0xFFFFFFFFL,
            flags = PacketParser.TCP_RST or PacketParser.TCP_ACK
        )
        writeToTun(rst)
    }

    private fun removeAndClose(conn: TcpConnection) {
        connections.remove(conn.key)
        closeConnectionResources(conn)
    }

    private fun closeConnectionResources(conn: TcpConnection) {
        try {
            conn.selectionKey?.cancel()
        } catch (_: Exception) {
        }
        try {
            conn.channel.close()
        } catch (_: Exception) {
        }
        conn.outboundQueue.clear()
        conn.clientOooBuffer.clear()
        conn.unackedFromServer.clear()
    }

    /**
     * Signed 32-bit wrap-safe sequence comparison: returns (a - b) as signed 32-bit difference.
     */
    private fun seqDiff(a: Long, b: Long): Long {
        return ((a - b).toInt()).toLong()
    }

    companion object {
        private const val MSS_SIZE = 1400
        private const val MAX_SEGMENT_PAYLOAD = 1360
        private const val MAX_IN_FLIGHT_BYTES = 65536
        private const val MAX_OOO_WINDOW_BYTES = 262_144L
        private const val MAX_OOO_SEGMENTS = 64
    }
}
