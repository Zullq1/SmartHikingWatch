package com.skripsi.smarthiking.model

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

enum class ClimberStatus(val code: Int, val label: String) {
    PRIMA(0, "PRIMA"),
    BAIK(1, "BAIK"),
    WASPADA(2, "WASPADA"),
    KRITIS(3, "KRITIS");

    companion object {
        fun fromCode(code: Int): ClimberStatus =
            entries.find { it.code == code } ?: BAIK
    }
}

enum class WatchEvent(val code: Byte) {
    NONE(0x00),
    SOS_TRIGGERED(0x01),
    REST_CHECKPOINT_TOGGLE(0x02)
}

data class TelemetryPacket(
    val heartRate: Int = 0,
    val spo2: Int = 0,
    val hrvRmssd: Int = 0,
    val lastIbiMs: Int = 0,
    val altitudeMeters: Int = 0,
    val batteryPercent: Int = 100,
    val isHrValid: Boolean = false,
    val isSpo2Valid: Boolean = false,
    val sequence: Int = 0
) {
    fun toByteArray(): ByteArray {
        val buffer = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(heartRate.coerceIn(0, 255).toByte())
        buffer.put(spo2.coerceIn(0, 100).toByte())
        buffer.putShort(hrvRmssd.coerceIn(0, 65535).toShort())
        buffer.putShort(lastIbiMs.coerceIn(0, 65535).toShort())
        buffer.putShort(altitudeMeters.coerceIn(-500, 9000).toShort())
        buffer.put(batteryPercent.coerceIn(0, 100).toByte())

        var flags = 0
        if (isHrValid) flags = flags or 0x01
        if (isSpo2Valid) flags = flags or 0x02
        buffer.put(flags.toByte())

        buffer.putShort((sequence and 0xFFFF).toShort())
        return buffer.array()
    }
}

data class DashboardCommand(
    val ikpScore: Int = 100,
    val status: ClimberStatus = ClimberStatus.PRIMA,
    val triggerHapticAlert: Boolean = false,
    val isRestingConfirmed: Boolean = false
) {
    companion object {
        fun fromBytes(bytes: ByteArray): DashboardCommand {
            if (bytes.isEmpty()) return DashboardCommand()
            val ikp = (bytes[0].toInt() and 0xFF).coerceIn(0, 100)
            val statusCode = if (bytes.size > 1) bytes[1].toInt() and 0xFF else 0
            val flags = if (bytes.size > 2) bytes[2].toInt() and 0xFF else 0

            return DashboardCommand(
                ikpScore = ikp,
                status = ClimberStatus.fromCode(statusCode),
                triggerHapticAlert = (flags and 0x01) != 0,
                isRestingConfirmed = (flags and 0x02) != 0
            )
        }
    }
}

class HrvRmssdCalculator(private val windowSize: Int = 20) {
    private val ibiWindow = ArrayDeque<Int>()

    @Synchronized
    fun addIbi(ibiMs: Int): Int {
        if (ibiMs !in 300..2000) return calculateRmssd()
        if (ibiWindow.size >= windowSize) {
            ibiWindow.removeFirst()
        }
        ibiWindow.addLast(ibiMs)
        return calculateRmssd()
    }

    @Synchronized
    fun calculateRmssd(): Int {
        if (ibiWindow.size < 3) return 0
        var sumSquaredDiff = 0.0
        var validPairs = 0

        for (i in 0 until ibiWindow.size - 1) {
            val diff = (ibiWindow[i + 1] - ibiWindow[i]).toDouble()
            if (abs(diff) <= 250.0) {
                sumSquaredDiff += diff * diff
                validPairs++
            }
        }
        return if (validPairs > 0) sqrt(sumSquaredDiff / validPairs).toInt() else 0
    }
}
