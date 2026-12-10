package com.example.protocol

import com.example.model.Direction

/**
 * Maps decoded game opcodes and optional payload metadata to line-2 traffic.log labels.
 *
 * Kept intentionally isolated so new opcodes and custom payload decoders can be added
 * without touching the VPN loop or framing logic.
 */
object PacketLabeler {

    private val KNOWN_OPCODES: Map<Int, String> = mapOf(
        -40 to "INIT",
        1 to "LOGIN",
        13 to "LOGIN_OPTION",
        4 to "MOVE",
        5 to "SYNC",
        7 to "SYNC",
        9 to "ATTACK",
        10 to "GOT_ATTACK",
        12 to "MAP_DATA",
        16 to "INVENTORY",
        18 to "SELL",
        23 to "SHOP",
        26 to "ENTITY_LIST",
        30 to "EXP",
        31 to "REVIVE",
        37 to "REVIVE_STEP",
        40 to "SKILL_BUFF",
        51 to "CHANGE_ZONE",
        59 to "POST_MAP_HANDSHAKE",
        -30 to "MENU",
        -32 to "DIALOG_CONFIRM",
        -51 to "SYNC"
    )

    fun buildLabel(
        direction: Direction,
        opcode: Byte,
        payload: ByteArray,
        extractedKey: ByteArray? = null
    ): String {
        val code = opcode.toInt()
        val baseLabel = KNOWN_OPCODES[code] ?: "undefined_$code"
        val sb = StringBuilder()
        sb.append('[').append(baseLabel).append(']')

        if (code == -40 && direction == Direction.SERVER_TO_CLIENT && extractedKey != null && extractedKey.isNotEmpty()) {
            val keyDecimal = extractedKey.joinToString(",") { (it.toInt() and 0xFF).toString() }
            sb.append("[SET_KEY:").append(keyDecimal).append(']')
        }

        if (code == 13 && direction == Direction.SERVER_TO_CLIENT) {
            appendLoginOptionDetails(payload, sb)
        }

        return sb.toString()
    }

    /**
     * Best-effort parser for server LOGIN_OPTION (opcode 13) character selection entries.
     * Format in HSO/Knight Age Online:
     *   count (1B) + [id (4B BE) + nameLen (2B BE) + name UTF-8 + optional appearance/level bytes]
     */
    private fun appendLoginOptionDetails(payload: ByteArray, sb: StringBuilder) {
        if (payload.size < 8) return
        val charCount = payload[0].toInt() and 0xFF
        if (charCount <= 0) return

        var offset = 1
        // Parse the first character entry for concise log annotation
        if (offset + 4 + 2 > payload.size) return

        val charId = readInt32(payload, offset)
        offset += 4

        val nameLen = readUInt16(payload, offset)
        offset += 2

        if (nameLen <= 0 || nameLen > 64 || offset + nameLen > payload.size) {
            sb.append("[ID:").append(charId).append(']')
            return
        }

        val nameBytes = payload.copyOfRange(offset, offset + nameLen)
        val charName = String(nameBytes, Charsets.UTF_8)
        offset += nameLen

        sb.append("[ID:").append(charId).append(']')
        if (charName.all { !it.isISOControl() }) {
            sb.append("[NAME:").append(charName).append(']')
        }

        // Try reading character level after part-array or fixed head/body/leg bytes
        val level = tryExtractCharacterLevel(payload, offset)
        if (level != null) {
            sb.append("[LEVEL:").append(level).append(']')
        }
    }

    private fun tryExtractCharacterLevel(payload: ByteArray, offsetAfterName: Int): Int? {
        if (offsetAfterName >= payload.size) return null

        // Pattern A (common in HSO): partCount (1B) + partCount bytes + level (2B BE)
        val partCount = payload[offsetAfterName].toInt() and 0xFF
        val levelOffsetPatternA = offsetAfterName + 1 + partCount
        if (partCount in 1..12 && levelOffsetPatternA + 2 <= payload.size) {
            val lvl = readUInt16(payload, levelOffsetPatternA)
            if (lvl in 1..1000) return lvl
        }

        // Pattern B: direct 1-byte clazz/head + 2-byte level or 3 appearance bytes + 2-byte level
        for (skip in intArrayOf(3, 4, 2, 1, 0)) {
            val pos = offsetAfterName + skip
            if (pos + 2 <= payload.size) {
                val lvl = readUInt16(payload, pos)
                if (lvl in 1..500) return lvl
            }
        }
        return null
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
}
