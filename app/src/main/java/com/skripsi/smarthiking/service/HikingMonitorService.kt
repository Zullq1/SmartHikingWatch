package com.skripsi.smarthiking.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.skripsi.smarthiking.ble.HikingGattServer
import com.skripsi.smarthiking.model.MonitorStateHolder
import com.skripsi.smarthiking.model.WatchEvent
import com.skripsi.smarthiking.sensors.HikingGpsManager
import com.skripsi.smarthiking.sensors.HikingSensorManager
import com.skripsi.smarthiking.sensors.WatchGpsStateHolder
import com.skripsi.smarthiking.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher

class HikingMonitorService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 101
        private const val CHANNEL_ID = "smart_hiking_channel"
    }

    private val telemetryThread = HandlerThread("HikingBLE").apply { start() }
    private val telemetry = Handler(telemetryThread.looper).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sensorManager: HikingSensorManager? = null
    private var gpsManager: HikingGpsManager? = null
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
    private val sessionCounter = SessionCounter()
    @Volatile private var lastIndexMs = 0L
    private var fallCountdownJob: Job? = null
    @Volatile private var isShuttingDown = false
    private var fgsHasLocation = false


    override fun onCreate() {
        super.onCreate()
        MonitorStateHolder.reset()
        WatchGpsStateHolder.reset()
        try {
            startForegroundNotification()
        } catch (e: Exception) {
            android.util.Log.e("Hiking", "Foreground notification failed", e)
            try {
                startForegroundNotification(simple = true)
            } catch (fallback: Exception) {
                android.util.Log.e("Hiking", "Cannot start foreground monitoring", fallback)
                android.widget.Toast.makeText(this, "Layanan gagal dimulai. Periksa izin sensor dan Bluetooth.", android.widget.Toast.LENGTH_LONG).show()
                stopSelf()
                return
            }
        }

        MonitorStateHolder.serviceRef = this
        acquireWakeLock()

        sensorManager = HikingSensorManager(
            context = this,
            onFallDetected = { handleFallDetected() }
        )

        gpsManager = HikingGpsManager(
            context = this,
            onLocationUpdated = { gps ->
                gattServer?.sendGps(gps.to12BytePacket())
            }
        )

        gattServer = HikingGattServer(
            context = this,
            onConnectionChanged = { connected, id ->
                if (!isShuttingDown) {
                    val now = SystemClock.elapsedRealtime()
                    if (connected) sessionCounter.select(id)
                    val started = sessionCounter.connection(connected, now)
                    val fresh = connected && started != MonitorStateHolder.uiState.value.sessionStartMs
                    if (fresh) sensorManager?.beginSession(now)
                    MonitorStateHolder.update {
                        it.copy(isBleConnected = connected, ikpReceived = false,
                            statusCode = if (fresh) 0 else it.statusCode,
                            isResting = if (fresh) false else it.isResting,
                            sessionStartMs = started)
                    }
                }
            },
            onDashboardCommand = { ikp, statusCode, triggerHaptic, isResting ->
                lastIndexMs = SystemClock.elapsedRealtime()
                MonitorStateHolder.update {
                    it.copy(ikpReceived = true, ikpScore = ikp, statusCode = statusCode, isResting = isResting)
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
        scope.launch(telemetry) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            var prevElapsed = SystemClock.elapsedRealtime()
            var prevUptime = SystemClock.uptimeMillis()
            var prevInteractive = power.isInteractive
            var prevLock = wakeLock?.isHeld == true
            var tick = 0
            while (isActive && !isShuttingDown) {
                val currentState = MonitorStateHolder.uiState.value

                val intervalMs = if (
                    currentState.statusCode >= 2 ||
                    currentState.isResting ||
                    currentState.fallAlertCountdown > 0
                ) 1000L else 3000L

                MonitorStateHolder.update { it.copy(samplingIntervalMs = intervalMs) }
                val waitStart = SystemClock.elapsedRealtime()
                delay(intervalMs)
                val afterDelay = SystemClock.elapsedRealtime()
                if (!isActive || isShuttingDown) break

                val mgr = sensorManager ?: continue
                if (tick % 3 == 0) mgr.requestFlush()
                mgr.refreshDynamicMetrics()
                if (tick++ % 15 == 0) runCatching { mgr.updateBattery() }

                val s = mgr.snapshot.value
                MonitorStateHolder.update {
                    val fresh = SystemClock.elapsedRealtime() - lastIndexMs <= 5500L &&
                        s.isOnBody && s.isHrValid && s.sampleNs > 0L &&
                        SystemClock.elapsedRealtimeNanos() - s.sampleNs in 0L..5_000_000_000L
                    it.copy(sensor = s, ikpReceived = it.ikpReceived && fresh)
                }

                val interactive = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowUptime = SystemClock.uptimeMillis()
                val elapsed = nowElapsed - prevElapsed
                val uptime = nowUptime - prevUptime
                val held = wakeLock?.isHeld == true
                val session = MonitorStateHolder.uiState.value
                if (session.sessionStartMs == null) {
                    prevElapsed = nowElapsed
                    prevUptime = nowUptime
                    prevInteractive = interactive
                    prevLock = held
                    continue
                }
                val seq = sessionCounter.next(session.sessionStartMs) ?: continue
                val packet = s.researchPacket(seq, interactive)
                try {
                    if (session.isBleConnected) gattServer?.sendTelemetry(packet)
                } catch (e: Exception) {
                    android.util.Log.e("Hiking", "BLE send failed", e)
                }
                val afterBle = SystemClock.elapsedRealtime()
                if (elapsed > 5500L || seq % 10 == 0) {
                    android.util.Log.i("Hiking", "timing seq=$seq wait=${afterDelay-waitStart} snapshot=${nowElapsed-afterDelay} send=${afterBle-nowElapsed}")
                }
                if (session.isBleConnected && (elapsed > 5500L || interactive != prevInteractive || seq % 10 == 0)) {
                    val timing = java.nio.ByteBuffer.allocate(17)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .put(0x60.toByte()).putShort(seq.toShort())
                        .putInt(elapsed.toInt()).putInt(uptime.toInt())
                        .putShort(intervalMs.toShort())
                        .put((if (prevInteractive) 1 else 0).toByte())
                        .put((if (interactive) 1 else 0).toByte())
                        .put((if (prevLock) 1 else 0).toByte())
                        .put((if (held) 1 else 0).toByte()).array()
                    launch {
                        delay(220L)
                        if (!isShuttingDown) gattServer?.sendTiming(timing)
                    }
                }
                prevElapsed = nowElapsed
                prevUptime = nowUptime
                prevInteractive = interactive
                prevLock = held
                if (seq % 10 == 0) {
                    android.util.Log.i("Hiking", "seq=$seq interactive=$interactive lock=${wakeLock?.isHeld}")
                }
                scope.launch(Dispatchers.IO) {
                    if (!isShuttingDown) recordBattery("sample", s.batteryPercent, interactive)
                }
            }
        }
    }

    fun toggleWatchGps() {
        if (WatchGpsStateHolder.state.value.isEnabled) {
            gpsManager?.stop()
            vibrateConfirm()
        } else {
            enableGpsIfPermitted()
            vibrateConfirm()
        }
    }

    fun enableGpsIfPermitted() {
        if (isShuttingDown) return
        if (!HikingGpsManager.hasFineLocationPermission(this)) {
            WatchGpsStateHolder.update { it.copy(isEnabled = false, hasFix = false, statusLabel = "IZIN") }
            return
        }
        refreshForegroundType()
        gpsManager?.start()
    }

    fun refreshForegroundType() {
        mainHandler.post {
            if (isShuttingDown) return@post
            val hasLoc = HikingGpsManager.hasAnyLocationPermission(this)
            if (hasLoc && !fgsHasLocation) {
                try {
                    startForegroundNotification()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stopSessionAndShutdown() {
        if (isShuttingDown) return
        isShuttingDown = true

        batteryBoundary("end")
        vibrateShutdown()
        MonitorStateHolder.update {
            it.copy(sessionStartMs = null, isSessionStopped = true, isBleConnected = false, bleAdvStatus = "STOPPED")
        }

        scope.cancel()
        telemetryThread.quitSafely()
        gpsManager?.stop()
        WatchGpsStateHolder.reset()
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
        enableGpsIfPermitted()
        fallCountdownJob = scope.launch {
            gattServer?.sendEvent(3.toByte())
            for (sec in 15 downTo 1) {
                MonitorStateHolder.update { it.copy(fallAlertCountdown = sec) }
                vibrateAlert(longAlert = false)
                delay(1000L)
            }
            MonitorStateHolder.update { it.copy(fallAlertCountdown = 0) }
            triggerSosEmergency(5.toByte())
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

    fun triggerSosEmergency() = triggerSosEmergency(WatchEvent.SOS_EMERGENCY)

    private fun triggerSosEmergency(code: Byte) {
        enableGpsIfPermitted()
        gattServer?.sendEvent(code)
        val currentGps = WatchGpsStateHolder.state.value
        if (currentGps.hasFix) {
            scope.launch {
                delay(150L)
                gattServer?.sendGps(currentGps.to12BytePacket())
            }
        }
        vibrateAlert(longAlert = true)
    }

    private fun vibrateConfirm() {
        sensorManager?.markVibration(120L)
        getVibrator()?.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun vibrateShutdown() {
        val pattern = longArrayOf(0, 120, 100, 260)
        sensorManager?.markVibration(pattern.sum())
        getVibrator()?.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    private fun vibrateAlert(longAlert: Boolean) {
        val vibrator = getVibrator() ?: return
        val pattern = if (longAlert) longArrayOf(0, 400, 150, 400, 150, 500) else longArrayOf(0, 250, 150, 250)
        sensorManager?.markVibration(pattern.sum())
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

    private fun startForegroundNotification(simple: Boolean = false) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Smart Hiking Monitor",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationBuilder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Smart Hiking Aktif")
            .setContentText("Ketuk untuk kembali memantau")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setContentIntent(pendingIntent)

        if (!simple) {
            val ongoingStatus = Status.Builder()
                .addTemplate("Smart Hiking Aktif")
                .build()

            val ongoingActivity = OngoingActivity.Builder(
                applicationContext,
                NOTIFICATION_ID,
                notificationBuilder
            )
                .setStaticIcon(android.R.drawable.ic_menu_compass)
                .setTouchIntent(pendingIntent)
                .setStatus(ongoingStatus)
                .build()

            ongoingActivity.apply(applicationContext)
        }

        val hasLoc = !simple && HikingGpsManager.hasAnyLocationPermission(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (Build.VERSION.SDK_INT >= 34) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            if (hasLoc) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            startForeground(NOTIFICATION_ID, notificationBuilder.build(), fgsType)
            fgsHasLocation = hasLoc
        } else {
            startForeground(NOTIFICATION_ID, notificationBuilder.build())
        }
    }

    override fun onDestroy() {
        if (!isShuttingDown) batteryBoundary("destroy")
        scope.cancel()
        telemetryThread.quitSafely()
        gpsManager?.stop()
        WatchGpsStateHolder.reset()
        sensorManager?.stop()
        gattServer?.stop()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        MonitorStateHolder.serviceRef = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
