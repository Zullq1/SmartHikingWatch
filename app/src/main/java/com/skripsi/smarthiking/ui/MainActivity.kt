package com.skripsi.smarthiking.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import com.skripsi.smarthiking.model.DashboardCommand
import com.skripsi.smarthiking.model.TelemetryPacket
import com.skripsi.smarthiking.service.HikingMonitorService

class MainActivity : ComponentActivity() {

    private var monitorService by mutableStateOf<HikingMonitorService?>(null)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as HikingMonitorService.LocalBinder
            monitorService = binder.getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            monitorService = null
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startAndBindMonitorService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRequiredPermissions()

        setContent {
            val service = monitorService
            if (service != null) {
                val telemetry by service.telemetry.collectAsState()
                val dashboard by service.dashboardState.collectAsState()
                val isConnected by service.isBleConnected.collectAsState()

                MonitorScreen(
                    telemetry = telemetry,
                    dashboard = dashboard,
                    isConnected = isConnected,
                    onSendEvent = { event -> service.sendWatchEvent(event) }
                )
            } else {
                MonitorScreen(
                    telemetry = TelemetryPacket(),
                    dashboard = DashboardCommand(),
                    isConnected = false,
                    onSendEvent = {}
                )
            }
        }
    }

    override fun onDestroy() {
        if (monitorService != null) {
            unbindService(serviceConnection)
        }
        super.onDestroy()
    }

    private fun requestRequiredPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private fun startAndBindMonitorService() {
        val intent = Intent(this, HikingMonitorService::class.java)
        startForegroundService(intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }
}
