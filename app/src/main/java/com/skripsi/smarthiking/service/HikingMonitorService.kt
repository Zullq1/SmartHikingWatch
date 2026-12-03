package com.skripsi.smarthiking.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.skripsi.smarthiking.ble.HikingGattServer
import com.skripsi.smarthiking.model.ClimberStatus
import com.skripsi.smarthiking.model.DashboardCommand
import com.skripsi.smarthiking.model.TelemetryPacket
import com.skripsi.smarthiking.model.WatchEvent
import com.skripsi.smarthiking.sensors.HikingSensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class HikingMonitorService : LifecycleService() {

    companion object {
        private const val CHANNEL_ID = "smart_hiking_monitor_channel"
        private const val NOTIFICATION_ID = 101
    }

    inner class LocalBinder : Binder() {
        fun getService(): HikingMonitorService = this@HikingMonitorService
    }

    private val binder = LocalBinder()
    private lateinit var sensorManager: HikingSensorManager
    private lateinit var gattServer: HikingGattServer
    private var wakeLock: PowerManager.WakeLock? = null

    private val _dashboardState = MutableStateFlow(DashboardCommand())
    val dashboardState: StateFlow<DashboardCommand> = _dashboardState.asStateFlow()

    val telemetry: StateFlow<TelemetryPacket>
        get() = sensorManager.telemetry

    val isBleConnected: StateFlow<Boolean>
        get() = gattServer.isConnected

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        acquirePartialWakeLock()

        sensorManager = HikingSensorManager(this)
        gattServer = HikingGattServer(this) { command ->
            handleDashboardCommand(command)
        }

        sensorManager.startSensors()
        gattServer.startServer()

        lifecycleScope.launch {
            sensorManager.telemetry.collect { packet ->
                gattServer.notifyTelemetry(packet)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        sensorManager.stopSensors()
        gattServer.stopServer()
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        super.onDestroy()
    }

    fun sendWatchEvent(event: WatchEvent) {
        gattServer.notifyWatchEvent(event)
        triggerShortFeedback()
    }

    private fun handleDashboardCommand(command: DashboardCommand) {
        _dashboardState.value = command
        if (command.triggerHapticAlert || command.status == ClimberStatus.KRITIS) {
            triggerEwsVibration(isCritical = command.status == ClimberStatus.KRITIS)
        }
    }

    private fun triggerEwsVibration(isCritical: Boolean) {
        val vibrator = getSystemVibrator() ?: return
        val pattern = if (isCritical) {
            longArrayOf(0, 400, 150, 400, 150, 600)
        } else {
            longArrayOf(0, 250, 200, 250)
        }
        vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    private fun triggerShortFeedback() {
        val vibrator = getSystemVibrator() ?: return
        vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun getSystemVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    private fun acquirePartialWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartHiking::MonitorWakeLock").apply {
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Smart Hiking Monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Pemantauan fisiologis pendaki dan koneksi BLE aktif"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Smart Hiking Aktif")
            .setContentText("Mengirim data sensor ke dasbor...")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }
}
