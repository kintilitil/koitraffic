package com.example.model

enum class Direction(val tag: String) {
    CLIENT_TO_SERVER("C->S"),
    SERVER_TO_CLIENT("S->C")
}

data class AppSettings(
    val serverIp: String = DEFAULT_SERVER_IP,
    val serverPort: Int = DEFAULT_SERVER_PORT,
    val filterGameTrafficOnly: Boolean = true
) {
    companion object {
        const val DEFAULT_SERVER_IP = "54.151.177.35"
        const val DEFAULT_SERVER_PORT = 19129
        const val ALT_SERVER_IP = "52.77.175.246"
        const val ALT_SERVER_PORT_19130 = 19130
    }
}

data class LoggedPacketItem(
    val id: Long,
    val shortTime: String,
    val fullTimestamp: String,
    val direction: Direction,
    val opcode: Byte,
    val label: String,
    val hexPreview: String
)

data class LogFileItem(
    val fileName: String,
    val filePath: String,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val isActiveRecording: Boolean
)

data class CaptureUiState(
    val isRecording: Boolean = false,
    val activeFileName: String? = null,
    val packetCount: Long = 0L,
    val bytesLogged: Long = 0L,
    val startTimeMillis: Long = 0L,
    val recentPackets: List<LoggedPacketItem> = emptyList(),
    val statusError: String? = null
)
