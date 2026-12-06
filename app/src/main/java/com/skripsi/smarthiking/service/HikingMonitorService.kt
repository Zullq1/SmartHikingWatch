package com.skripsi.smarthiking

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.*
import kotlinx.coroutines.*

class HikingMonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var sensorManager: HikingSensorManager
    private lateinit var gattServer: HikingGattServer
    private var wakeLock: PowerManager.WakeLock? = null
    private var packetSequence: Int = 0
    private var fallCountdownJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        MonitorStateHolder.serviceRef = this
        startForegroundNotification()
        acquireWakeLock()

        sensorManager = HikingSensorManager(
            context = this,
            onFallDetected = { handleFallDetected() }
        )

        gattServer = HikingGattServer(
            context = this,
            onConnectionChanged = { connected ->
                MonitorStateHolder.update { it.copy(isBleConnected = connected) }
            },
            onDashboardCommand = { ikp, statusCode, triggerHaptic, isResting ->
                MonitorStateHolder.update {
                    it.copy(ikpScore = ikp, statusCode = statusCode, isResting = isResting)
                }
                if (triggerHaptic) vibrateAlert(longAlert = (statusCode >= 3))
            }
        )

        sensorManager.start()
        gattServer.start()
        startAdaptiveTelemetryLoop()
    }

    private fun startAdaptiveTelemetryLoop() {
        scope.launch {
            while (isActive) {
                val currentState = MonitorStateHolder.uiState.value

                // Adaptive BLE Sampling Rate:
                // 1 Hz (1000 ms) saat WASPADA/KRITIS, Istirahat Pos (HRR 1m), atau Deteksi Jatuh
                // 0.2 Hz (5000 ms) saat PRIMA/BAIK untuk menghemat baterai Wear OS
                val intervalMs = if (
                    currentState.statusCode >= 2 ||
                    currentState.isResting ||
                    currentState.fallAlertCountdown > 0
                ) 1000L else 5000L

                MonitorStateHolder.update { it.copy(samplingIntervalMs = intervalMs) }
                delay(intervalMs)

                if (packetSequence % 15 == 0) sensorManager.updateBattery()

                val s = sensorManager.snapshot.value
                MonitorStateHolder.update { it.copy(sensor = s) }

                val packet = s.to12BytePacket(packetSequence++)
                gattServer.sendTelemetry(packet)
            }
        }
    }

    private fun handleFallDetected() {
        if (fallCountdownJob?.isActive == true) return
        fallCountdownJob = scope.launch {
            for (sec in 15 downTo 1) {
                MonitorStateHolder.update { it.copy(fallAlertCountdown = sec) }
                vibrateAlert(longAlert = false)
                delay(1000L)
            }
            MonitorStateHolder.update { it.copy(fallAlertCountdown = 0) }
            triggerSosEmergency()
        }
    }

    fun cancelFallAlert() {
        fallCountdownJob?.cancel()
        fallCountdownJob = null
        MonitorStateHolder.update { it.copy(fallAlertCountdown = 0) }
        vibrateConfirm()
    }

    fun triggerPosToggle() {
        val nextRest = !MonitorStateHolder.uiState.value.isResting
        MonitorStateHolder.update { it.copy(isResting = nextRest) }
        gattServer.sendEvent(WatchEvent.POS_TOGGLE)
        vibrateConfirm()
    }

    fun triggerSosEmergency() {
        gattServer.sendEvent(WatchEvent.SOS_EMERGENCY)
        vibrateAlert(longAlert = true)
    }

    private fun vibrateConfirm() {
        getVibrator()?.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun vibrateAlert(longAlert: Boolean) {
        val vibrator = getVibrator() ?: return
        val pattern = if (longAlert) longArrayOf(0, 400, 150, 400, 150, 500) else longArrayOf(0, 250, 150, 250)
        vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    @Suppress("DEPRECATION")
    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartHiking::SensorWakeLock")
        wakeLock?.acquire(12 * 60 * 60 * 1000L)
    }

    private fun startForegroundNotification() {
        val channelId = "smart_hiking_channel"
        val channel = NotificationChannel(channelId, "Smart Hiking Monitor", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Smart Hiking Aktif")
            .setContentText("Adaptive BLE, Fall SOS & Sensor Aktif")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        startForeground(101, notification)
    }

    override fun onDestroy() {
        scope.cancel()
        sensorManager.stop()
        gattServer.stop()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        MonitorStateHolder.serviceRef = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
