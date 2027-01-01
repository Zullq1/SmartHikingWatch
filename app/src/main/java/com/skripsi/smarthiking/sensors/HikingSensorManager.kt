package com.skripsi.smarthiking.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener2
import android.os.HandlerThread
import android.os.Handler
import android.hardware.SensorManager
import android.os.BatteryManager
import com.skripsi.smarthiking.model.SensorSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class HikingSensorManager(
    context: Context,
    private val onFallDetected: () -> Unit
) : SensorEventListener2 {
    private val worker = HandlerThread("HikingSensors").apply { start() }
    private val handler = Handler(worker.looper)
    @Volatile private var stopped = false
    @Volatile private var flushPending = false
    override fun onFlushCompleted(sensor: Sensor) {
        if (sensor.type == Sensor.TYPE_HEART_RATE) android.util.Log.d("Hiking", "HR flush complete")
    }
    fun requestFlush() {
        if (stopped || flushPending) return
        flushPending = true
        handler.post {
            try {
                if (!stopped && !sensorManager.flush(this)) android.util.Log.w("Hiking", "Sensor flush unavailable")
            } catch (e: RuntimeException) {
                android.util.Log.w("Hiking", "Flush failed", e)
            } finally { flushPending = false }
        }
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    private val hrSensor = Sensor.TYPE_HEART_RATE
    private val pressureSensor = Sensor.TYPE_PRESSURE
    private val accelSensor = Sensor.TYPE_ACCELEROMETER
    private val magnetSensor = Sensor.TYPE_MAGNETIC_FIELD
    private val stepDetectorSensor = Sensor.TYPE_STEP_DETECTOR
    private val stepCounterSensor = Sensor.TYPE_STEP_COUNTER
    private val offBodySensor = Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT

    private val _snapshot = MutableStateFlow(SensorSnapshot())
    val snapshot: StateFlow<SensorSnapshot> = _snapshot.asStateFlow()

    private val ibiWindow = ArrayDeque<Int>()
    private val hrSparkline = ArrayDeque<Int>()
    private val hrvSparkline = ArrayDeque<Int>()
    private val maxSparklinePoints = 24

    // Pedometer Hybrid (Hardware Step Detector + Real-Time Accelerometer Peak Detector)
    private val stepTimestamps = ArrayDeque<Long>()
    private var sessionSteps = 0
    private val motionGuard = MotionGuard()
    private var sessionSince = 0L

    @Synchronized
    fun markVibration(durationMs: Long) {
        motionGuard.suppress(android.os.SystemClock.elapsedRealtime(), durationMs)
        prevAccelMagnitude = 9.81f
    }

    @Synchronized
    fun beginSession(now: Long) {
        sessionSince = now
        hrSparkline.clear()
        hrvSparkline.clear()
        altitudeHistory.clear()
        _snapshot.value = _snapshot.value.copy(hrHistory = emptyList(), hrvHistory = emptyList(), climbRateMpm = 0)
        motionGuard.reset(now)
        sessionSteps = 0
        stepTimestamps.clear()
        lastAccelStepMs = 0L
        lastHwStepMs = 0L
        smoothedEnmo = 0f
        prevAccelMagnitude = 9.81f
        refreshDynamicMetrics()
    }
    private var lastAccelStepMs = 0L
    private var lastHwStepMs = 0L
    private var prevAccelMagnitude = 9.81f

    // Akselerometer ENMO (Intensitas Gerak 0-100%)
    private var smoothedEnmo = 0f

    // Laju Kenaikan Elevasi Barometer (m/menit)
    private val altitudeHistory = ArrayDeque<Pair<Long, Int>>()

    private val gravityReading = FloatArray(3)
    private val magnetReading = FloatArray(3)
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var hasGravity = false
    private var hasMagnet = false
    private var lastCompassUpdateMs = 0L

    private var impactTimestampMs = 0L
    private var postImpactStillSamples = 0
    private var lastFallTriggerMs = 0L

    fun start() {
        registerSafe(hrSensor, SensorManager.SENSOR_DELAY_NORMAL)
        registerSafe(pressureSensor, SensorManager.SENSOR_DELAY_NORMAL)
        registerSafe(accelSensor, SensorManager.SENSOR_DELAY_GAME)
        registerSafe(magnetSensor, SensorManager.SENSOR_DELAY_UI)
        registerSafe(stepDetectorSensor, SensorManager.SENSOR_DELAY_NORMAL)
        registerSafe(stepCounterSensor, SensorManager.SENSOR_DELAY_NORMAL)
        registerSafe(offBodySensor, SensorManager.SENSOR_DELAY_NORMAL)
        updateBattery()
    }

    private fun registerSafe(type: Int, rate: Int) {
        val wake = sensorManager.getDefaultSensor(type, true)
        val normal = sensorManager.getDefaultSensor(type)
        for (sensor in listOfNotNull(wake, normal).distinct()) {
            try {
                if (sensorManager.registerListener(this, sensor, rate, 0, handler)) {
                    android.util.Log.i("Hiking", "sensor=$type wake=${sensor.isWakeUpSensor}")
                    return
                }
            } catch (e: RuntimeException) { android.util.Log.w("Hiking", "Sensor $type failed", e) }
        }
        android.util.Log.w("Hiking", "No sensor registered: $type")
    }

    fun stop() {
        if (stopped) return
        stopped = true
        sensorManager.unregisterListener(this)
        handler.removeCallbacksAndMessages(null)
        worker.quitSafely()
    }

    @Synchronized
    fun updateBattery() {
        val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (level in 0..100) {
            _snapshot.value = _snapshot.value.copy(batteryPercent = level)
        }
    }

    @Synchronized
    fun refreshDynamicMetrics() {
        val now = System.currentTimeMillis()
        while (stepTimestamps.isNotEmpty() && now - stepTimestamps.first() > 20_000L) {
            stepTimestamps.removeFirst()
        }
        val lastStepMs = stepTimestamps.lastOrNull() ?: 0L
        val active = (now - lastStepMs) <= 3500L && stepTimestamps.isNotEmpty()
        val spm = if (active) {
            if (stepTimestamps.size >= 2) {
                val spanSec = ((stepTimestamps.last() - stepTimestamps.first()) / 1000.0).coerceAtLeast(1.0)
                (((stepTimestamps.size - 1) / spanSec) * 60.0).roundToInt().coerceIn(20, 220)
            } else {
                60
            }
        } else {
            0
        }
        val motionPct = ((smoothedEnmo / 4.5f) * 100f).roundToInt().coerceIn(0, 100)

        _snapshot.value = _snapshot.value.copy(
            cadenceSpm = spm,
            isStepActive = active,
            motionIntensity = motionPct,
            stepCountSession = sessionSteps
        )
    }

    private fun registerStepEvent(now: Long) {
        stepTimestamps.addLast(now)
        sessionSteps++
        refreshDynamicMetrics()
    }

    @Synchronized
    override fun onSensorChanged(event: SensorEvent?) {
        if (stopped) return
        event ?: return
        val eventMs = event.timestamp / 1_000_000L
        when (event.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values.firstOrNull()?.toInt() ?: 0
                val valid = event.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW && bpm in 35..230
                if (valid) {
                    processHeartRate(bpm, event.timestamp)
                } else {
                    _snapshot.value = _snapshot.value.copy(isHrValid = false)
                }
            }

            Sensor.TYPE_PRESSURE -> {
                val hpa = event.values.firstOrNull() ?: return
                if (hpa > 300f) {
                    val alt = SensorManager.getAltitude(
                        SensorManager.PRESSURE_STANDARD_ATMOSPHERE,
                        hpa
                    ).roundToInt()
                    processAltitudeAndClimbRate(alt)
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                val now = System.currentTimeMillis()
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                System.arraycopy(event.values, 0, gravityReading, 0, 3)
                hasGravity = true

                val magnitude = sqrt(ax * ax + ay * ay + az * az)
                if (eventMs < sessionSince || motionGuard.blocked(eventMs)) {
                    processFallDetection(magnitude)
                    return
                }
                val enmo = abs(magnitude - 9.81f)
                smoothedEnmo = (0.18f * enmo) + (0.82f * smoothedEnmo)

                // Deteksi puncak ayunan langkah langsung dari akselerometer (> 11.4 m/s²)
                if (prevAccelMagnitude <= 11.4f && magnitude > 11.4f && magnitude < 28.0f) {
                    if ((now - lastAccelStepMs) >= 340L && (now - lastHwStepMs) >= 340L) {
                        lastAccelStepMs = now
                        registerStepEvent(now)
                    }
                }
                prevAccelMagnitude = magnitude

                processFallDetection(magnitude)
                updateCompassIfReady()
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, magnetReading, 0, 3)
                hasMagnet = true
                updateCompassIfReady()
            }

            Sensor.TYPE_STEP_DETECTOR -> {
                if (eventMs < sessionSince || motionGuard.blocked(eventMs)) return
                val now = System.currentTimeMillis()
                lastHwStepMs = now
                // Hindari penghitungan ganda jika baru terdeteksi akselerometer < 350 ms lalu
                if ((now - lastAccelStepMs) >= 350L) {
                    registerStepEvent(now)
                }
            }

            Sensor.TYPE_STEP_COUNTER -> {
                val totalSinceBoot = event.values.firstOrNull()?.toInt() ?: return
                val hwDelta = motionGuard.count(totalSinceBoot, eventMs)
                if (hwDelta > sessionSteps) {
                    sessionSteps = hwDelta
                    _snapshot.value = _snapshot.value.copy(stepCountSession = sessionSteps)
                }
            }

            Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> {
                val onBody = (event.values.firstOrNull() ?: 1f) != 0f
                _snapshot.value = _snapshot.value.copy(isOnBody = onBody)
            }
        }
    }

    private fun processHeartRate(bpm: Int, sampleNs: Long) {
        var freshIbi = false
        val estimatedIbi = (60000.0 / bpm).toInt()
        if (estimatedIbi in 300..2000) {
            val prevIbi = ibiWindow.lastOrNull()
            if (prevIbi == null || abs(estimatedIbi - prevIbi) <= 250) {
                if (ibiWindow.size >= 20) ibiWindow.removeFirst()
                ibiWindow.addLast(estimatedIbi)
                freshIbi = true
            }
        }

        val rmssd = calculateRmssd()

        if (hrSparkline.size >= maxSparklinePoints) hrSparkline.removeFirst()
        hrSparkline.addLast(bpm)

        if (freshIbi && rmssd > 0) {
            if (hrvSparkline.size >= maxSparklinePoints) hrvSparkline.removeFirst()
            hrvSparkline.addLast(rmssd)
        }

        _snapshot.value = _snapshot.value.copy(
            heartRate = bpm,
            hrvRmssd = rmssd,
            lastIbiMs = estimatedIbi,
            isHrValid = true,
            sampleNs = sampleNs,
            estimateValid = freshIbi && rmssd > 0,
            hrHistory = hrSparkline.toList(),
            hrvHistory = hrvSparkline.toList()
        )
    }

    private fun processAltitudeAndClimbRate(altMeters: Int) {
        val now = System.currentTimeMillis()
        altitudeHistory.addLast(now to altMeters)
        while (altitudeHistory.size > 2 && now - altitudeHistory.first().first > 60_000L) {
            altitudeHistory.removeFirst()
        }

        var climbRate = 0
        if (altitudeHistory.size >= 2) {
            val oldest = altitudeHistory.first()
            val dtMinutes = (now - oldest.first) / 60_000.0
            if (dtMinutes >= 0.25) {
                climbRate = ((altMeters - oldest.second) / dtMinutes).roundToInt().coerceIn(-120, 120)
            }
        }

        _snapshot.value = _snapshot.value.copy(
            altitudeMeters = altMeters, altitudeValid = true,
            climbRateMpm = climbRate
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

    private fun processFallDetection(magnitude: Float) {
        val now = System.currentTimeMillis()

        if (magnitude > 33.0f && (now - lastFallTriggerMs > 30_000L)) {
            impactTimestampMs = now
            postImpactStillSamples = 0
            return
        }

        if (impactTimestampMs > 0L) {
            val elapsed = now - impactTimestampMs
            if (elapsed in 1500L..12_000L) {
                if (abs(magnitude - 9.81f) < 1.6f) {
                    postImpactStillSamples++
                    if (postImpactStillSamples >= 350) {
                        impactTimestampMs = 0L
                        lastFallTriggerMs = now
                        onFallDetected()
                    }
                } else if (abs(magnitude - 9.81f) > 4.5f) {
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

    @Synchronized
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_HEART_RATE && accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) {
            _snapshot.value = _snapshot.value.copy(isHrValid = false)
        }
    }
}
