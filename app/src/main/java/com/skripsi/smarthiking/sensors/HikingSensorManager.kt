package com.smarthiking.watch

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class HikingSensorManager(
    context: Context,
    private val onFallDetected: () -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    private val hrSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
    private val pressureSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magnetSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val spo2Sensor: Sensor? = findSpo2Sensor()

    private val _snapshot = MutableStateFlow(
        SensorSnapshot(isSpo2HardwareAvailable = spo2Sensor != null)
    )
    val snapshot: StateFlow<SensorSnapshot> = _snapshot.asStateFlow()

    // Window IBI & Riwayat Sparkline
    private val ibiWindow = ArrayDeque<Int>()
    private val hrSparkline = ArrayDeque<Int>()
    private val hrvSparkline = ArrayDeque<Int>()
    private val maxSparklinePoints = 24

    // Buffer Kompas Magnetometer
    private val gravityReading = FloatArray(3)
    private val magnetReading = FloatArray(3)
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var hasGravity = false
    private var hasMagnet = false
    private var lastCompassUpdateMs = 0L

    // State Deteksi Jatuh (Tahap 1: Benturan Keras -> Tahap 2: Diam 10 Detik)
    private var impactTimestampMs = 0L
    private var postImpactStillSamples = 0
    private var lastFallTriggerMs = 0L

    private fun findSpo2Sensor(): Sensor? {
        return sensorManager.getSensorList(Sensor.TYPE_ALL).firstOrNull { s ->
            val typeStr = s.stringType.lowercase()
            val nameStr = s.name.lowercase()
            typeStr.contains("spo2") || typeStr.contains("oxygen") ||
                nameStr.contains("spo2") || nameStr.contains("oxygen")
        }
    }

    fun start() {
        hrSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        pressureSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        magnetSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        spo2Sensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        updateBattery()
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        ibiWindow.clear()
        hrSparkline.clear()
        hrvSparkline.clear()
    }

    fun updateBattery() {
        val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (level in 0..100) {
            _snapshot.value = _snapshot.value.copy(batteryPercent = level)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        when (event.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values.firstOrNull()?.toInt() ?: 0
                val valid = event.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW && bpm in 35..230
                if (valid) {
                    processHeartRate(bpm)
                } else {
                    _snapshot.value = _snapshot.value.copy(isHrValid = false)
                }
            }

            Sensor.TYPE_PRESSURE -> {
                val hpa = event.values.firstOrNull() ?: return
                if (hpa > 300f) {
                    val alt = SensorManager.getAltitude(
                        SensorManager.PRESSURE_STANDARD_ATMHERE,
                        hpa
                    ).roundToInt()
                    _snapshot.value = _snapshot.value.copy(altitudeMeters = alt)
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, gravityReading, 0, 3)
                hasGravity = true
                processFallDetection(event.values[0], event.values[1], event.values[2])
                updateCompassIfReady()
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, magnetReading, 0, 3)
                hasMagnet = true
                updateCompassIfReady()
            }

            else -> {
                // Pembacaan SpO2 jika sensor tersedia di firmware jam
                if (spo2Sensor != null && event.sensor.type == spo2Sensor.type) {
                    val spo2Val = event.values.firstOrNull()?.roundToInt() ?: 0
                    if (spo2Val in 60..100) {
                        _snapshot.value = _snapshot.value.copy(
                            spo2 = spo2Val,
                            isSpo2Valid = true
                        )
                    }
                }
            }
        }
    }

    private fun processHeartRate(bpm: Int) {
        val estimatedIbi = (60000.0 / bpm).toInt()
        if (estimatedIbi in 300..2000) {
            val prevIbi = ibiWindow.lastOrNull()
            if (prevIbi == null || abs(estimatedIbi - prevIbi) <= 250) {
                if (ibiWindow.size >= 20) ibiWindow.removeFirst()
                ibiWindow.addLast(estimatedIbi)
            }
        }

        val rmssd = calculateRmssd()

        if (hrSparkline.size >= maxSparklinePoints) hrSparkline.removeFirst()
        hrSparkline.addLast(bpm)

        if (rmssd > 0) {
            if (hrvSparkline.size >= maxSparklinePoints) hrvSparkline.removeFirst()
            hrvSparkline.addLast(rmssd)
        }

        _snapshot.value = _snapshot.value.copy(
            heartRate = bpm,
            hrvRmssd = rmssd,
            lastIbiMs = estimatedIbi,
            isHrValid = true,
            hrHistory = hrSparkline.toList(),
            hrvHistory = hrvSparkline.toList()
        )
    }

    private fun calculateRmssd(): Int {
        if (ibiWindow.size < 3) return 0
        var sumSq = 0.0
        var count = 0
        val list = ibiWindow.toList()
        for (i in 1 until list.size) {
            val diff = (list[i] - list[i - 1]).toDouble()
            sumSq += diff * diff
            count++
        }
        return if (count > 0) sqrt(sumSq / count).toInt() else 0
    }

    private fun processFallDetection(ax: Float, ay: Float, az: Float) {
        val now = System.currentTimeMillis()
        val magnitude = sqrt(ax * ax + ay * ay + az * az) // Gravitasi normal ~ 9.81 m/s^2

        // Tahap 1: Deteksi benturan keras mendadak (> 25.5 m/s^2 atau ~2.6 G)
        if (magnitude > 25.5f && (now - lastFallTriggerMs > 30_000L)) {
            impactTimestampMs = now
            postImpactStillSamples = 0
            return
        }

        // Tahap 2: Evaluasi fase diam tidak bergerak selama 10 detik pasca benturan
        if (impactTimestampMs > 0L) {
            val elapsed = now - impactTimestampMs
            if (elapsed in 1500L..12_000L) {
                if (abs(magnitude - 9.81f) < 1.6f) {
                    postImpactStillSamples++
                    // Pada SENSOR_DELAY_GAME (~50Hz), ~350 sampel diam = ~7-10 detik tak bergerak
                    if (postImpactStillSamples >= 350) {
                        impactTimestampMs = 0L
                        lastFallTriggerMs = now
                        onFallDetected()
                    }
                } else if (abs(magnitude - 9.81f) > 4.5f) {
                    // Pendaki kembali bergerak aktif -> batalkan dugaan jatuh
                    impactTimestampMs = 0L
                    postImpactStillSamples = 0
                }
            } else if (elapsed > 12_000L) {
                impactTimestampMs = 0L
            }
        }
    }

    private fun updateCompassIfReady() {
        if (!hasGravity || !hasMagnet) return
        val now = System.currentTimeMillis()
        if (now - lastCompassUpdateMs < 250L) return
        lastCompassUpdateMs = now

        if (SensorManager.getRotationMatrix(rotationMatrix, null, gravityReading, magnetReading)) {
            SensorManager.getOrientation(rotationMatrix, orientationAngles)
            val deg = ((Math.toDegrees(orientationAngles[0].toDouble()) + 360.0) % 360.0).roundToInt()
            val dirs = arrayOf("U", "TL", "T", "TG", "S", "BD", "B", "BL")
            val cardinal = dirs[((deg + 22) / 45) % 8]
            _snapshot.value = _snapshot.value.copy(azimuthDeg = deg, cardinalDir = cardinal)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_HEART_RATE && accuracy == SensorManager.SENSOR_STATUS_UNCONTACT) {
            _snapshot.value = _snapshot.value.copy(isHrValid = false)
        }
    }
}
