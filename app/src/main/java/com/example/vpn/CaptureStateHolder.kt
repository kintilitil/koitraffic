package com.example.vpn

import com.example.model.CaptureUiState
import com.example.model.LoggedPacketItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.ArrayDeque

/**
 * In-process state bridge between VpnCaptureService and MainActivity.
 */
object CaptureStateHolder {

    private const val MAX_RECENT_PACKETS = 100

    private val _uiState = MutableStateFlow(CaptureUiState())
    val uiState: StateFlow<CaptureUiState> = _uiState.asStateFlow()

    private val recentBuffer = ArrayDeque<LoggedPacketItem>(MAX_RECENT_PACKETS + 1)
    private val bufferLock = Any()

    fun onRecordingStarted(fileName: String) {
        synchronized(bufferLock) {
            recentBuffer.clear()
        }
        _uiState.value = CaptureUiState(
            isRecording = true,
            activeFileName = fileName,
            packetCount = 0L,
            bytesLogged = 0L,
            startTimeMillis = System.currentTimeMillis(),
            recentPackets = emptyList(),
            statusError = null
        )
    }

    fun onPacketLogged(item: LoggedPacketItem, entryBytes: Long) {
        val snapshot: List<LoggedPacketItem>
        synchronized(bufferLock) {
            recentBuffer.addFirst(item)
            while (recentBuffer.size > MAX_RECENT_PACKETS) {
                recentBuffer.removeLast()
            }
            snapshot = recentBuffer.toList()
        }
        _uiState.update { current ->
            current.copy(
                packetCount = current.packetCount + 1L,
                bytesLogged = current.bytesLogged + entryBytes,
                recentPackets = snapshot
            )
        }
    }

    fun onRecordingStopped(error: String? = null) {
        _uiState.update { current ->
            current.copy(
                isRecording = false,
                activeFileName = null,
                statusError = error
            )
        }
    }

    fun clearError() {
        _uiState.update { it.copy(statusError = null) }
    }
}
