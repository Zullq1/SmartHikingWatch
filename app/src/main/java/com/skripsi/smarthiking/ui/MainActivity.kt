package com.skripsi.smarthiking.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material.*
import com.skripsi.smarthiking.model.MonitorStateHolder
import com.skripsi.smarthiking.model.WatchUiState
import com.skripsi.smarthiking.sensors.HikingGpsManager
import com.skripsi.smarthiking.sensors.WatchGpsStateHolder
import com.skripsi.smarthiking.service.HikingMonitorService
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private var permissionsGranted by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        checkAndStartService()
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (HikingGpsManager.hasFineLocationPermission(this)) {
            MonitorStateHolder.serviceRef?.refreshForegroundType()
            MonitorStateHolder.serviceRef?.enableGpsIfPermitted()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRequiredPermissions()

        setContent {
            MaterialTheme {
                if (!permissionsGranted) {
                    PermissionPromptScreen(onRetry = { requestRequiredPermissions() })
                } else {
                    SmartHikingPagerRoot(
                        onRequestLocation = {
                            locationPermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!MonitorStateHolder.uiState.value.isSessionStopped) {
            checkAndStartService()
        }
    }

    private fun requiredPermissions(): Array<String> {
        val perms = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return perms.toTypedArray()
    }

    private fun requestRequiredPermissions() {
        checkAndStartService()
        if (!permissionsGranted || !HikingGpsManager.hasFineLocationPermission(this)) {
            permissionLauncher.launch(requiredPermissions())
        }
    }

    private fun checkAndStartService() {
        val coreGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.BODY_SENSORS
        ) == PackageManager.PERMISSION_GRANTED && (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || (
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            )
        )

        permissionsGranted = coreGranted
        if (coreGranted) {
            if (MonitorStateHolder.serviceRef == null) {
                try {
                    startForegroundService(Intent(this, HikingMonitorService::class.java))
                } catch (_: Exception) {
                }
            } else {
                MonitorStateHolder.serviceRef?.refreshForegroundType()
            }
        }
    }
}

@Composable
fun PermissionPromptScreen(onRetry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0F19))
            .padding(16.dp)
    ) {
        Text(
            text = "Izin Sensor & BLE Diperlukan",
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(10.dp))
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF10B981)),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().height(40.dp)
        ) {
            Text("IZINKAN", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = Color.Black)
        }
    }
}

@Composable
fun SmartHikingPagerRoot(onRequestLocation: () -> Unit) {
    val state by MonitorStateHolder.uiState.collectAsState()
    val context = LocalContext.current
    var currentPage by remember { mutableStateOf(0) }
    var dragAccum by remember { mutableStateOf(0f) }

    LaunchedEffect(state.isSessionStopped) {
        if (state.isSessionStopped) {
            delay(300L)
            (context as? Activity)?.finishAndRemoveTask()
        }
    }

    val bgTint = when (state.statusCode) {
        3 -> Color(0xFF450A0A)
        2 -> Color(0xFF451A03)
        1 -> Color(0xFF0C192E)
        else -> Color(0xFF061A14)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgTint)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { dragAccum = 0f },
                    onHorizontalDrag = { _, dragAmount -> dragAccum += dragAmount },
                    onDragEnd = {
                        if (dragAccum < -45f && currentPage == 0) currentPage = 1
                        else if (dragAccum > 45f && currentPage == 1) currentPage = 0
                    }
                )
            }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        if (state.fallAlertCountdown > 0) {
            FallAlertOverlay(secondsLeft = state.fallAlertCountdown)
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (state.isBleConnected) Color(0xFF10B981) else Color(0xFFF59E0B))
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    val rateLabel = if (state.samplingIntervalMs <= 1000L) "1Hz" else "3s"
                    Text(
                        text = if (state.isBleConnected) "BLE · $rateLabel" else state.bleAdvStatus,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.LightGray
                    )
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (currentPage == 0) {
                        MainIkpPage(state)
                    } else {
                        TelemetryCompassPage(state, onRequestLocation = onRequestLocation)
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
                ) {
                    repeat(2) { idx ->
                        Box(
                            modifier = Modifier
                                .size(if (currentPage == idx) 8.dp else 6.dp)
                                .clip(CircleShape)
                                .background(if (currentPage == idx) Color(0xFF10B981) else Color(0xFF4B5563))
                                .clickable { currentPage = idx }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MainIkpPage(state: WatchUiState) {
    var sosArmed by remember { mutableStateOf(false) }

    LaunchedEffect(sosArmed) {
        if (sosArmed) {
            delay(4000L)
            sosArmed = false
        }
    }

    val accentColor = when (state.statusCode) {
        3 -> Color(0xFFEF4444)
        2 -> Color(0xFFF59E0B)
        1 -> Color(0xFF3B82F6)
        else -> Color(0xFF10B981)
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = "INDEKS KONDISI", fontSize = 10.sp, color = accentColor, fontWeight = FontWeight.Bold)
            Text(
                text = "${state.ikpScore}",
                fontSize = 42.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White
            )
            Text(
                text = "❤ ${state.sensor.heartRate} bpm · 🥾 ${state.sensor.cadenceSpm} spm",
                fontSize = 11.sp,
                color = Color(0xFFD1D5DB),
                fontWeight = FontWeight.SemiBold
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = { MonitorStateHolder.serviceRef?.triggerPosToggle() },
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = if (state.isResting) Color(0xFF2563EB) else Color(0xFF1F2937)
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).height(40.dp)
            ) {
                Text(
                    text = if (state.isResting) "Lanjut" else "Pos",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Button(
                onClick = {
                    if (!sosArmed) {
                        sosArmed = true
                    } else {
                        sosArmed = false
                        MonitorStateHolder.serviceRef?.triggerSosEmergency()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = if (sosArmed) Color(0xFFF59E0B) else Color(0xFFDC2626)
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).height(40.dp)
            ) {
                Text(
                    text = if (sosArmed) "KIRIM?" else "SOS",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = if (sosArmed) Color.Black else Color.White
                )
            }
        }
    }
}

@Composable
fun TelemetryCompassPage(
    state: WatchUiState,
    onRequestLocation: () -> Unit
) {
    val s = state.sensor
    val gps by WatchGpsStateHolder.state.collectAsState()
    val context = LocalContext.current

    val gpsBg = when {
        gps.isEnabled && gps.hasFix -> Color(0xFF065F46)
        gps.isEnabled -> Color(0xFF92400E)
        else -> Color(0xFF374151)
    }
    val gpsTextColor = when {
        gps.isEnabled && gps.hasFix -> Color(0xFFA7F3D0)
        gps.isEnabled -> Color(0xFFFDE68A)
        else -> Color(0xFFE5E7EB)
    }
    val gpsBtnLabel = when {
        gps.isEnabled && gps.hasFix -> "GPS ±${gps.accuracyMeters}m"
        gps.isEnabled -> "GPS ${gps.statusLabel}"
        gps.statusLabel == "OFF" -> "GPS OFF"
        else -> "GPS ${gps.statusLabel}"
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
        modifier = Modifier.fillMaxSize().padding(vertical = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0x66111827), RoundedCornerShape(10.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("❤ ${s.heartRate} bpm", fontSize = 9.sp, color = Color(0xFF10B981), fontWeight = FontWeight.Bold)
                Text("💓 HRV ${s.hrvRmssd} ms", fontSize = 9.sp, color = Color(0xFFA78BFA), fontWeight = FontWeight.Bold)
            }
            Spacer(modifier = Modifier.height(2.dp))
            DualSparklineCanvas(
                hrData = s.hrHistory,
                hrvData = s.hrvHistory,
                modifier = Modifier.fillMaxWidth().height(20.dp)
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0x66111827), RoundedCornerShape(10.dp))
                    .padding(vertical = 3.dp, horizontal = 3.dp)
            ) {
                Text("KADENS/GERAK", fontSize = 8.sp, color = Color(0xFF9CA3AF), fontWeight = FontWeight.Bold)
                Text("${s.cadenceSpm} spm", fontSize = 13.sp, color = Color(0xFF38BDF8), fontWeight = FontWeight.ExtraBold)
                Text("Gerak ${s.motionIntensity}%", fontSize = 8.sp, color = Color.LightGray)
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0x66111827), RoundedCornerShape(10.dp))
                    .padding(vertical = 3.dp, horizontal = 3.dp)
            ) {
                Text("ELEVASI/ARAH", fontSize = 8.sp, color = Color(0xFF9CA3AF), fontWeight = FontWeight.Bold)
                Text("${s.altitudeMeters}m", fontSize = 13.sp, color = Color(0xFFF59E0B), fontWeight = FontWeight.ExtraBold)
                Text("${s.azimuthDeg}° ${s.cardinalDir}", fontSize = 8.sp, color = Color.LightGray)
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = {
                    if (!gps.isEnabled && !HikingGpsManager.hasFineLocationPermission(context)) {
                        onRequestLocation()
                    } else {
                        MonitorStateHolder.serviceRef?.toggleWatchGps()
                    }
                },
                colors = ButtonDefaults.buttonColors(backgroundColor = gpsBg),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f).height(30.dp)
            ) {
                Text(gpsBtnLabel, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = gpsTextColor)
            }

            Button(
                onClick = { MonitorStateHolder.serviceRef?.stopSessionAndShutdown() },
                colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF374151)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f).height(30.dp)
            ) {
                Text("AKHIRI", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFCA5A5))
            }
        }
    }
}

@Composable
fun DualSparklineCanvas(hrData: List<Int>, hrvData: List<Int>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        fun drawLineSeries(values: List<Int>, color: Color) {
            if (values.size < 2) return
            val minV = values.min().toFloat()
            val maxV = values.max().toFloat()
            val range = (maxV - minV).coerceAtLeast(10f)
            val stepX = size.width / (values.size - 1).coerceAtLeast(1)

            val path = Path()
            values.forEachIndexed { idx, v ->
                val x = idx * stepX
                val normY = (v - minV) / range
                val y = size.height - (normY * (size.height - 6f) + 3f)
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path = path, color = color, style = Stroke(width = 3f, cap = StrokeCap.Round))
        }

        drawLineSeries(hrData, Color(0xFF10B981))
        drawLineSeries(hrvData, Color(0xFFA78BFA))
    }
}

@Composable
fun FallAlertOverlay(secondsLeft: Int) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF7F1D1D), RoundedCornerShape(16.dp))
            .padding(12.dp)
    ) {
        Text("⚠️ JATUH TERDETEKSI", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = Color.Yellow)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "SOS dikirim dalam\n$secondsLeft detik",
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(10.dp))
        Button(
            onClick = { MonitorStateHolder.serviceRef?.cancelFallAlert() },
            colors = ButtonDefaults.buttonColors(backgroundColor = Color.White),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(38.dp)
        ) {
            Text("SAYA AMAN (BATAL)", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = Color.Black)
        }
    }
}
