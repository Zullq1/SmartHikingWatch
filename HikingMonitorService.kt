package com.skripsi.smarthiking.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import com.skripsi.smarthiking.ble.HikingGattServer
import com.skripsi.smarthiking.model.MonitorStateHolder
import com.skripsi.smarthiking.model.WatchEvent
import com.skripsi.smarthiking.sensors.HikingSensorManager
import kotlinx.coroutines.*

class HikingMonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sensorManager: HikingSensorManager? = null
    private var gattServer: HikingGattServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val sessionStarted = System.currentTimeMillis()
    private var lastBatterySave = 0L
    private var lastInteractive: Boolean? = null

    @Synchronized
    private fun recordBattery(phase: String, percent: Int, interactive: Boolean) {
        val t = System.currentTimeMillis()
        if (phase == "sample" && lastInteractive == interactive && t - lastBatterySave < 30000L) return
        runCatching {
            val file = java.io.File(filesDir, "battery_" + sessionStarted + ".log")
            if (!file.exists()) file.writeText("epoch_ms,phase,percent,interactive\n")
            file.appendText(listOf(t, phase, percent.takeIf { it in 0..100 } ?: "", interactive).joinToString(",") + "\n")
            lastBatterySave = t
            lastInteractive = interactive
        }.onFailure { android.util.Log.w("Hiking", "Battery journal", it) }
    }
    private fun batteryBoundary(phase: String) {
        val m = sensorManager ?: return
        m.updateBattery()
        recordBattery(phase, m.snapshot.value.batteryPercent, (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive)
    }
    private var packetSequence: Int = 0
    private var fallCountdownJob: Job? = null
    private var isShuttingDown = false

    override fun onCreate() {
        super.onCreate()
        MonitorStateHolder.reset()
        try {
            startForegroundNotification()
        } catch (_: Exception) {
        }

        MonitorStateHolder.serviceRef = this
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
            },
            onAdvStatusChanged = { status ->
                MonitorStateHolder.update { it.copy(bleAdvStatus = status) }
            },
            onStopSessionRequested = {
                stopSessionAndShutdown()
            }
        )

        sensorManager?.start()
        batteryBoundary("start")
        gattServer?.start()
        startAdaptiveTelemetryLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    private fun startAdaptiveTelemetryLoop() {
        scope.launch {
            while (isActive && !isShuttingDown) {
                val currentState = MonitorStateHolder.uiState.value

                val intervalMs = if (
                    currentState.statusCode >= 2 ||
                    currentState.isResting ||
                    currentState.fallAlertCountdown > 0
                ) 1000L else 3000L

                MonitorStateHolder.update { it.copy(samplingIntervalMs = intervalMs) }
                delay(intervalMs)

                val mgr = sensorManager ?: continue
                mgr.refreshDynamicMetrics()
                mgr.updateBattery()

                val s = mgr.snapshot.value
                MonitorStateHolder.update { it.copy(sensor = s) }

                val interactive = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
                recordBattery("sample", s.batteryPercent, interactive)
                val packet = s.researchPacket(packetSequence++, interactive)
                gattServer?.sendTelemetry(packet)
            }
        }
    }

    fun stopSessionAndShutdown() {
        if (isShuttingDown) return
        isShuttingDown = true

        batteryBoundary("end")
        vibrateShutdown()
        MonitorStateHolder.update {
            it.copy(isSessionStopped = true, isBleConnected = false, bleAdvStatus = "STOPPED")
        }

        scope.cancel()
        sensorManager?.stop()
        gattServer?.stop()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        MonitorStateHolder.serviceRef = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun handleFallDetected() {
        if (fallCountdownJob?.isActive == true) return
        fallCountdownJob = scope.launch {
            gattServer?.sendEvent(3.toByte())
            for (sec in 15 downTo 1) {
                MonitorStateHolder.update { it.copy(fallAlertCountdown = sec) }
                vibrateAlert(longAlert = false)
                delay(1000L)
            }
            MonitorStateHolder.update { it.copy(fallAlertCountdown = 0) }
            gattServer?.sendEvent(5.toByte())
            vibrateAlert(longAlert = true)
        }
    }

    fun cancelFallAlert() {
        if (fallCountdownJob?.isActive == true) gattServer?.sendEvent(4.toByte())
        fallCountdownJob?.cancel()
        fallCountdownJob = null
        MonitorStateHolder.update { it.copy(fallAlertCountdown = 0) }
        vibrateConfirm()
    }

    fun triggerPosToggle() {
        val nextRest = !MonitorStateHolder.uiState.value.isResting
        MonitorStateHolder.update { it.copy(isResting = nextRest) }
        gattServer?.sendEvent(WatchEvent.POS_TOGGLE)
        vibrateConfirm()
    }

    fun triggerSosEmergency() {
        gattServer?.sendEvent(WatchEvent.SOS_EMERGENCY)
        vibrateAlert(longAlert = true)
    }

    private fun vibrateConfirm() {
        getVibrator()?.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun vibrateShutdown() {
        val pattern = longArrayOf(0, 120, 100, 260)
        getVibrator()?.vibrate(VibrationEffect.createWaveform(pattern, -1))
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
            .setContentText("HR, HRV, Kadens, Gerak & Barometer Aktif")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
        } else {
            startForeground(101, notification)
        }
    }

    override fun onDestroy() {
        if (!isShuttingDown) batteryBoundary("destroy")
        scope.cancel()
        sensorManager?.stop()
        gattServer?.stop()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        MonitorStateHolder.serviceRef = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
