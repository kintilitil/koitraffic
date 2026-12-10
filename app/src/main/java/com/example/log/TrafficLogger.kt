package com.example.log

import com.example.model.Direction
import com.example.model.LoggedPacketItem
import com.example.protocol.GameMessageSplitter
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Writes decoded game messages in the exact 2-line traffic.log format expected
 * by the laptop Python parser:
 *
 *   [Sat Nov 21 14:15:55 WIB 2026][C->S] type : -40, msg:
 *   [Sat Nov 21 14:15:55 WIB 2026][C->S] [INIT]
 *
 * Disk writes run on a dedicated single-thread executor so the VPN/Selector
 * thread never stalls on flash storage I/O.
 */
class TrafficLogger(
    filesDir: File,
    private val onPacketLogged: (LoggedPacketItem, Long) -> Unit
) {
    val logFile: File
    private val writer: BufferedWriter
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TrafficLoggerWriter").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val packetCounter = AtomicLong(0L)

    private val jakartaTz: TimeZone = TimeZone.getTimeZone("Asia/Jakarta")
    private val fullDateFormat = SimpleDateFormat("EEE MMM dd HH:mm:ss zzz yyyy", Locale.ENGLISH).apply {
        timeZone = jakartaTz
    }
    private val shortTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).apply {
        timeZone = jakartaTz
    }

    init {
        if (!filesDir.exists()) {
            filesDir.mkdirs()
        }
        val fileDateFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = jakartaTz
        }
        val baseName = "traffic-${fileDateFmt.format(Date())}"
        var candidate = File(filesDir, "$baseName.log")
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(filesDir, "$baseName-$suffix.log")
            suffix++
        }
        logFile = candidate
        writer = BufferedWriter(OutputStreamWriter(FileOutputStream(logFile, true), Charsets.UTF_8))
    }

    fun logMessage(message: GameMessageSplitter.DecodedGameMessage, nowMillis: Long = System.currentTimeMillis()) {
        if (closed.get()) return
        val id = packetCounter.incrementAndGet()

        val hexPayload = formatHexBytes(message.payload)
        val line1Suffix = if (hexPayload.isEmpty()) "" else " $hexPayload"

        val now = Date(nowMillis)
        val timestamp: String
        val shortTime: String
        synchronized(fullDateFormat) {
            val rawTs = fullDateFormat.format(now)
            // Some Android CLDR versions format Asia/Jakarta zzz as GMT+07:00 in Locale.ENGLISH;
            // normalize to WIB to match the Python parser expectation.
            timestamp = rawTs.replace("GMT+07:00", "WIB").replace("GMT+7", "WIB")
            shortTime = shortTimeFormat.format(now)
        }

        val line1 = "[$timestamp][${message.direction.tag}] type : ${message.opcode.toInt()}, msg:$line1Suffix"
        val line2 = "[$timestamp][${message.direction.tag}] ${message.label}"
        val entryBytes = (line1.length + line2.length + 2).toLong()

        val previewHex = if (message.payload.isEmpty()) {
            "(kosong)"
        } else if (message.payload.size <= 16) {
            hexPayload
        } else {
            formatHexBytes(message.payload, 16) + " … (${message.payload.size}B)"
        }

        val uiItem = LoggedPacketItem(
            id = id,
            shortTime = shortTime,
            fullTimestamp = timestamp,
            direction = message.direction,
            opcode = message.opcode,
            label = message.label,
            hexPreview = previewHex
        )

        ioExecutor.execute {
            if (!closed.get()) {
                try {
                    writer.write(line1)
                    writer.newLine()
                    writer.write(line2)
                    writer.newLine()
                    writer.flush()
                } catch (_: Exception) {
                }
            }
        }

        onPacketLogged(uiItem, entryBytes)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ioExecutor.shutdown()
        try {
            ioExecutor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            writer.flush()
            writer.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun formatHexBytes(bytes: ByteArray, limit: Int = bytes.size): String {
            if (bytes.isEmpty() || limit <= 0) return ""
            val count = minOf(bytes.size, limit)
            val sb = StringBuilder(count * 3 - 1)
            for (i in 0 until count) {
                if (i > 0) sb.append(' ')
                val v = bytes[i].toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        /**
         * Pure formatting helper exposed for unit testing line-for-line parity.
         */
        fun formatLogPair(
            timestamp: String,
            direction: Direction,
            opcode: Byte,
            payload: ByteArray,
            label: String
        ): Pair<String, String> {
            val hex = formatHexBytes(payload)
            val suffix = if (hex.isEmpty()) "" else " $hex"
            val line1 = "[$timestamp][${direction.tag}] type : ${opcode.toInt()}, msg:$suffix"
            val line2 = "[$timestamp][${direction.tag}] $label"
            return line1 to line2
        }
    }
}
