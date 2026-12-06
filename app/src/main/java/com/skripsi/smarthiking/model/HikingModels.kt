package com.skripsi.smarthiking

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class SensorSnapshot(
    val heartRate: Int = 0,
    val spo2: Int = 0,
    val hrvRmssd: Int = 0,
    val lastIbiMs: Int = 0,
    val altitudeMeters: Int = 0,
    val batteryPercent: Int = 100,
    val isHrValid: Boolean = false,
    val isSpo2Valid: Boolean = false,
    val isSpo2HardwareAvailable: Boolean = false,
    val azimuthDeg: Int = 0,
    val cardinalDir: String = "U",
    val hrHistory: List<Int> = emptyList(),
    val hrvHistory: List<Int> = emptyList()
) {
    fun to12BytePacket(sequence: Int): ByteArray {
        var flags = 0
        if (isHrValid) flags = flags or 0x01
        if (isSpo2Valid) flags = flags or 0x02

        return ByteBuffer.allocate(12)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(heartRate.coerceIn(0, 255).toByte())                    // Byte 0: HR (bpm)
            .put(spo2.coerceIn(0, 255).toByte())                         // Byte 1: SpO2 (%)
            .putShort(hrvRmssd.coerceIn(0, 65535).toShort())             // Byte 2-3: HRV RMSSD (ms)
            .putShort(lastIbiMs.coerceIn(0, 65535).toShort())            // Byte 4-5: IBI (ms)
            .putShort(altitudeMeters.coerceIn(-32768, 32767).toShort())  // Byte 6-7: Elevasi (mdpl)
            .put(batteryPercent.coerceIn(0, 100).toByte())               // Byte 8: Baterai (%)
            .put(flags.toByte())                                           // Byte 9: Flags validitas
            .putShort((sequence and 0xFFFF).toShort())                   // Byte 10-11: Sequence
            .array()
    }
}

object WatchEvent {
    const val SOS_EMERGENCY: Byte = 0x01
    const val POS_TOGGLE: Byte = 0x02
}

data class WatchUiState(
    val isBleConnected: Boolean = false,
    val ikpScore: Int = 100,
    val statusCode: Int = 0, // 0=PRIMA, 1=BAIK, 2=WASPADA, 3=KRITIS
    val isResting: Boolean = false,
    val samplingIntervalMs: Long = 1000L, // 1000ms (1Hz) atau 5000ms (0.2Hz Hemat Daya)
    val fallAlertCountdown: Int = 0,      // >0 berarti deteksi jatuh aktif & menghitung mundur ke SOS
    val sensor: SensorSnapshot = SensorSnapshot()
)

object MonitorStateHolder {
    private val _uiState = MutableStateFlow(WatchUiState())
    val uiState: StateFlow<WatchUiState> = _uiState.asStateFlow()

    var serviceRef: HikingMonitorService? = null

    fun update(transform: (WatchUiState) -> WatchUiState) {
        _uiState.value = transform(_uiState.value)
    }
}
