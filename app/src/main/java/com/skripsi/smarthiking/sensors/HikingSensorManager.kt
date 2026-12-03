package com.skripsi.smarthiking.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.util.Log
import com.skripsi.smarthiking.model.HrvRmssdCalculator
import com.skripsi.smarthiking.model.TelemetryPacket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.pow

class HikingSensorManager(private val context: Context) : SensorEventListener {

    companion object {
        private const val TAG = "HikingSensorManager"
        private const val SEA_LEVEL_PRESSURE_HPA = 1013.25f
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val hrvCalculator = HrvRmssdCalculator(windowSize = 20)

    private val _telemetry = MutableStateFlow(TelemetryPacket())
    val telemetry: StateFlow<TelemetryPacket> = _telemetry.asStateFlow()

    private var currentHr = 0
    private var currentSpo2 = 0
    private var currentRmssd = 0
    private var lastIbi = 0
    private var currentAltitude = 0
    private var hrValid = false
    private var spo2Valid = false
    private var seqCounter = 0

    private var emitterJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun startSensors() {
        val pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
        if (pressureSensor != null) {
            sensorManager.registerListener(this, pressureSensor, 5_000_000)
        } else {
            Log.w(TAG, "Barometer tidak ditemukan pada perangkat")
        }

        val hrSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        if (hrSensor != null) {
            sensorManager.registerListener(this, hrSensor, SensorManager.SENSOR_DELAY_NORMAL)
        }

        emitterJob?.cancel()
        emitterJob = scope.launch {
            while (isActive) {
                val battery = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                seqCounter = (seqCounter + 1) and 0xFFFF

                _telemetry.value = TelemetryPacket(
                    heartRate = currentHr,
                    spo2 = currentSpo2,
                    hrvRmssd = currentRmssd,
                    lastIbiMs = lastIbi,
                    altitudeMeters = currentAltitude,
                    batteryPercent = battery.coerceIn(0, 100),
                    isHrValid = hrValid,
                    isSpo2Valid = spo2Valid,
                    sequence = seqCounter
                )
                delay(1000L)
            }
        }
    }

    fun stopSensors() {
        emitterJob?.cancel()
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        when (event.sensor.type) {
            Sensor.TYPE_PRESSURE -> {
                val pressureHpa = event.values[0]
                if (pressureHpa > 0f) {
                    val alt = 44330.0 * (1.0 - (pressureHpa / SEA_LEVEL_PRESSURE_HPA).toDouble().pow(0.1903))
                    currentAltitude = alt.toInt()
                }
            }
            Sensor.TYPE_HEART_RATE -> {
                val hr = event.values[0].toInt()
                if (hr in 35..220 && event.accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE) {
                    currentHr = hr
                    hrValid = true
                    val approxIbi = 60_000 / hr
                    lastIbi = approxIbi
                    currentRmssd = hrvCalculator.addIbi(approxIbi)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_HEART_RATE && accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
            hrValid = false
        }
    }
}
