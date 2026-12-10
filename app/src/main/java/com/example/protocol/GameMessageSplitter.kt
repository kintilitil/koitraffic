package com.example.protocol

import com.example.model.Direction

/**
 * Reassembles framed game messages from raw TCP byte streams in both directions
 * for a single TCP connection, tracking the INIT (-40) session key exchange.
 *
 * Frame layout:
 *   [opcode: 1 byte, signed] [payloadLength: 2 bytes, big-endian] [payload: payloadLength bytes]
 *
 * XOR stream behavior:
 *   - Before the server replies to opcode -40 (INIT), all bytes are raw/unencrypted.
 *   - The server's -40 payload contains [keyLength (1 byte), keyBytes...].
 *   - Every subsequent byte in BOTH directions (including opcode and length bytes)
 *     is XORed with key[cur], incrementing cur = (cur + 1) % key.length continuously
 *     across messages. Each direction maintains its own independent rolling index.
 */
class GameMessageSplitter(
    private val onMessage: (DecodedGameMessage) -> Unit
) {
    data class DecodedGameMessage(
        val direction: Direction,
        val opcode: Byte,
        val payload: ByteArray,
        val label: String
    )

    @Volatile
    private var sessionKey: ByteArray? = null

    private val c2sDecoder = DirectionStreamDecoder(Direction.CLIENT_TO_SERVER)
    private val s2cDecoder = DirectionStreamDecoder(Direction.SERVER_TO_CLIENT)

    fun onClientToServerBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        c2sDecoder.feed(bytes)
    }

    fun onServerToClientBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        s2cDecoder.feed(bytes)
    }

    private inner class DirectionStreamDecoder(
        private val direction: Direction
    ) {
        private var keyIndex = 0
        private val header = ByteArray(3)
        private var headerBytesRead = 0
        private var payloadBuffer: ByteArray? = null
        private var payloadBytesRead = 0

        fun feed(chunk: ByteArray) {
            for (rawByte in chunk) {
                val decodedByte = decodeByte(rawByte)
                val activePayload = payloadBuffer
                if (activePayload == null) {
                    header[headerBytesRead++] = decodedByte
                    if (headerBytesRead == 3) {
                        val payloadLen = ((header[1].toInt() and 0xFF) shl 8) or
                            (header[2].toInt() and 0xFF)
                        if (payloadLen == 0) {
                            emitCompleteFrame(header[0], ByteArray(0))
                            headerBytesRead = 0
                        } else {
                            payloadBuffer = ByteArray(payloadLen)
                            payloadBytesRead = 0
                        }
                    }
                } else {
                    activePayload[payloadBytesRead++] = decodedByte
                    if (payloadBytesRead == activePayload.size) {
                        emitCompleteFrame(header[0], activePayload)
                        payloadBuffer = null
                        payloadBytesRead = 0
                        headerBytesRead = 0
                    }
                }
            }
        }

        private fun decodeByte(wireByte: Byte): Byte {
            val key = sessionKey ?: return wireByte
            if (key.isEmpty()) return wireByte
            val decoded = (wireByte.toInt() xor (key[keyIndex].toInt() and 0xFF)).toByte()
            keyIndex = (keyIndex + 1) % key.size
            return decoded
        }

        private fun emitCompleteFrame(opcode: Byte, payload: ByteArray) {
            var extractedKey: ByteArray? = null
            if (direction == Direction.SERVER_TO_CLIENT && opcode == (-40).toByte() && sessionKey == null) {
                extractedKey = extractKeyFromInitPayload(payload)
                if (extractedKey != null) {
                    // Activate rolling XOR for all bytes following this server INIT message
                    sessionKey = extractedKey
                }
            }
            val label = PacketLabeler.buildLabel(
                direction = direction,
                opcode = opcode,
                payload = payload,
                extractedKey = extractedKey
            )
            onMessage(
                DecodedGameMessage(
                    direction = direction,
                    opcode = opcode,
                    payload = payload,
                    label = label
                )
            )
        }
    }

    private fun extractKeyFromInitPayload(payload: ByteArray): ByteArray? {
        if (payload.isEmpty()) return null
        val keyLen = payload[0].toInt() and 0xFF
        if (keyLen <= 0 || payload.size < 1 + keyLen) return null
        return payload.copyOfRange(1, 1 + keyLen)
    }
}
