package com.skripsi.smarthiking.model

import com.skripsi.smarthiking.service.HikingMonitorService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class SensorSnapshot(
    val heartRate: Int = 0,
    val cadenceSpm: Int = 0,
    val hrvRmssd: Int = 0,
    val lastIbiMs: Int = 0,
    val altitudeMeters: Int = 0,
    val motionIntensity: Int = 0,
    val climbRateMpm: Int = 0,
    val stepCountSession: Int = 0,
    val batteryPercent: Int = 255,
    val sampleNs: Long = 0L,
    val estimateValid: Boolean = false,
    val altitudeValid: Boolean = false,
    val isHrValid: Boolean = false,
    val isOnBody: Boolean = true,
    val isStepActive: Boolean = false,
    val azimuthDeg: Int = 0,
    val cardinalDir: String = "U",
    val hrHistory: List<Int> = emptyList(),
    val hrvHistory: List<Int> = emptyList()
) {
    fun researchPacket(sequence: Int, interactive: Boolean): ByteArray {
        var flags = 0
        if (isHrValid) flags = flags or 0x01
        if (isOnBody) flags = flags or 0x02
        if (isStepActive) flags = flags or 0x04

        if (estimateValid) flags = flags or 8
        if (altitudeValid) flags = flags or 16
        if (interactive) flags = flags or 32
        val age = if (sampleNs == 0L) 65535L else
            ((android.os.SystemClock.elapsedRealtimeNanos() - sampleNs) / 1000000L).coerceIn(0L, 65534L)
        return ByteBuffer.allocate(20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(heartRate.coerceIn(0, 255).toByte())
            .put(cadenceSpm.coerceIn(0, 255).toByte())
            .putShort(hrvRmssd.coerceIn(0, 65535).toShort())
            .putShort(lastIbiMs.coerceIn(0, 65535).toShort())
            .putShort(altitudeMeters.coerceIn(-32768, 32767).toShort())
            .put(motionIntensity.coerceIn(0, 100).toByte())
            .put(climbRateMpm.coerceIn(-128, 127).toByte())
            .putShort(stepCountSession.coerceIn(0, 65535).toShort())
            .put(batteryPercent.coerceIn(0, 255).toByte())
            .put(flags.toByte())
            .putShort((sequence and 0xFFFF).toShort())
            .putShort((sampleNs / 1000000L).toShort())
            .putShort(age.toShort())
            .array()
    }
}

object WatchEvent {
    const val SOS_EMERGENCY: Byte = 0x01
    const val POS_TOGGLE: Byte = 0x02
}

data class WatchUiState(
    val sessionStartMs: Long? = null,
    val isBleConnected: Boolean = false,
    val bleAdvStatus: String = "INIT BLE",
    val ikpScore: Int = 100,
    val ikpReceived: Boolean = false,
    val statusCode: Int = 0,
    val isResting: Boolean = false,
    val isSessionStopped: Boolean = false,
    val samplingIntervalMs: Long = 1000L,
    val fallAlertCountdown: Int = 0,
    val sensor: SensorSnapshot = SensorSnapshot()
)

object MonitorStateHolder {
    private val _uiState = MutableStateFlow(WatchUiState())
    val uiState: StateFlow<WatchUiState> = _uiState.asStateFlow()

    var serviceRef: HikingMonitorService? = null

    fun reset() {
        _uiState.value = WatchUiState()
    }

    @Synchronized
    fun update(transform: (WatchUiState) -> WatchUiState) {
        _uiState.value = transform(_uiState.value)
    }
}
