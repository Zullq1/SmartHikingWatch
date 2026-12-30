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
            colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF55E6AC)),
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

    val accent = when {
        !state.ikpReceived -> Frost
        state.statusCode == 3 -> Coral
        state.statusCode == 2 -> Amber
        state.statusCode == 1 -> Ice
        else -> Pine
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Ink).pointerInput(state.fallAlertCountdown > 0) {
            detectHorizontalDragGestures(
                onDragStart = { dragAccum = 0f },
                onHorizontalDrag = { _, dx -> dragAccum += dx },
                onDragEnd = {
                    if (state.fallAlertCountdown == 0 && kotlin.math.abs(dragAccum) > 28.dp.toPx()) {
                        currentPage = (currentPage + if (dragAccum < 0) 1 else -1).coerceIn(0, 2)
                    }
                }
            )
        }, contentAlignment = Alignment.Center
    ) {
        val scale = minOf(maxWidth.value, maxHeight.value) / 192f
        val density = androidx.compose.ui.platform.LocalDensity.current
        CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
            androidx.compose.ui.unit.Density(density.density * scale, density.fontScale.coerceIn(0.95f, 1.08f))) {
            Box(Modifier.size(192.dp), contentAlignment = Alignment.Center) {
                if (state.fallAlertCountdown > 0) {
                    FallAlertOverlay(state.fallAlertCountdown)
                } else {
                    val s = state.sensor
                    val bat = if (s.batteryPercent in 0..100) "  ·  ${s.batteryPercent}%" else ""
                    val link = if (state.isBleConnected) "BLE  ${state.samplingIntervalMs/1000}s" else state.bleAdvStatus
                    Canvas(Modifier.fillMaxSize()) {
                        val stroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
                        val corner = androidx.compose.ui.geometry.Offset(5.dp.toPx(),5.dp.toPx())
                        val bounds = androidx.compose.ui.geometry.Size(182.dp.toPx(),182.dp.toPx())
                        drawArc(Track,132f,276f,false,corner,bounds,style=stroke)
                        if (state.ikpReceived && currentPage == 0) {
                            drawArc(accent,132f,276f*state.ikpScore.coerceIn(0,100)/100f,false,corner,bounds,style=stroke)
                        }
                        if (currentPage == 0) {
                            val peaks = Path().apply {
                                moveTo(30.dp.toPx(),98.dp.toPx())
                                lineTo(55.dp.toPx(),69.dp.toPx())
                                lineTo(78.dp.toPx(),88.dp.toPx())
                                lineTo(122.dp.toPx(),48.dp.toPx())
                                lineTo(162.dp.toPx(),98.dp.toPx())
                                close()
                            }
                            drawPath(peaks,Color(0xFF10312D))
                        }
                    }
                    Box(Modifier.align(Alignment.TopCenter).padding(top=15.dp)) {
                        Label(link + bat,10,if(state.isBleConnected) Pine else Amber)
                    }
                    when (currentPage) {
                        0 -> IndexFace(state,accent)
                        1 -> SensorFace(state)
                        else -> TrailFace(state,onRequestLocation)
                    }
                    Row(Modifier.align(Alignment.BottomCenter).padding(bottom=12.dp), horizontalArrangement=Arrangement.spacedBy(4.dp)){
                        repeat(3){ i ->
                            Box(Modifier.size(if(currentPage==i) 12.dp else 4.dp,4.dp)
                                .background(if(currentPage==i) Pine else Frost.copy(alpha=0.4f),CircleShape))
                        }
                    }
                }
            }
        }
    }
}

private val Ink = Color(0xFF061312)
private val Track = Color(0xFF1D3936)
private val Pine = Color(0xFF55E6AC)
private val Frost = Color(0xFFB5CFC9)
private val Ice = Color(0xFF78D7F4)
private val Amber = Color(0xFFFFC46A)
private val Coral = Color(0xFFFF7777)

@Composable
private fun Label(value: String, pt: Int, tint: Color = Color.White) {
    Text(value, fontSize=pt.sp, fontWeight=FontWeight.Bold, color=tint, maxLines=1, textAlign=TextAlign.Center)
}

@Composable
private fun Action(label: String, bg: Color, onTap: () -> Unit) {
    Box(Modifier.size(58.dp,34.dp).clip(CircleShape).background(bg).clickable(onClick=onTap),
        contentAlignment=Alignment.Center) { Label(label,11) }
}

private fun validHr(s: com.skripsi.smarthiking.model.SensorSnapshot): Boolean =
    s.isOnBody && s.isHrValid && s.sampleNs > 0L &&
        (android.os.SystemClock.elapsedRealtimeNanos()-s.sampleNs) in 0L..5_000_000_000L

@Composable
private fun IndexFace(state: WatchUiState, accent: Color) {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { delay(4000L); armed=false } }
    val s = state.sensor
    val category = when {
        !state.isBleConnected -> "HUBUNGKAN"
        !state.ikpReceived -> "MENUNGGU"
        state.statusCode == 3 -> "KRITIS"
        state.statusCode == 2 -> "WASPADA"
        state.statusCode == 1 -> "BAIK"
        else -> "PRIMA"
    }
    Column(Modifier.width(152.dp), horizontalAlignment=Alignment.CenterHorizontally) {
        Label("I K P",10,Frost)
        Label(if(state.ikpReceived) state.ikpScore.toString() else "—",40)
        Label(category,12,accent)
        Spacer(Modifier.height(3.dp))
        Label((if(validHr(s)) s.heartRate.toString() else "—")+" bpm   ·   "+s.cadenceSpm+" spm",11)
        Spacer(Modifier.height(5.dp))
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Action(if(state.isResting) "Lanjut" else "Pos",Track) { MonitorStateHolder.serviceRef?.triggerPosToggle() }
            Action(if(armed) "Kirim?" else "SOS", if(armed)Color(0xFFAE480E) else Color(0xFFB52E42)){
                if(armed) MonitorStateHolder.serviceRef?.triggerSosEmergency()
                armed = !armed
            }
        }
    }
}

@Composable
private fun SensorFace(state: WatchUiState) {
    val s=state.sensor
    Column(Modifier.width(144.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Label("FISIOLOGI",10,Frost)
        Spacer(Modifier.height(5.dp))
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                Label(if(validHr(s)) s.heartRate.toString() else "—",23,Pine)
                Label("HR · bpm",10)
            }
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                Label(if(validHr(s)&&s.estimateValid) s.hrvRmssd.toString() else "—",23,Color(0xFFC4ABFF))
                Label("Est. HRV · ms",10)
            }
        }
        DualSparklineCanvas(s.hrHistory,s.hrvHistory,Modifier.fillMaxWidth().height(38.dp).padding(vertical=4.dp))
        Label("${s.stepCountSession} langkah",12)
        Label("Gerak ${s.motionIntensity}%  ·  ${s.cadenceSpm} spm",10,Frost)
    }
}

@Composable
private fun TrailFace(state: WatchUiState,onRequestLocation: () -> Unit) {
    val gps by WatchGpsStateHolder.state.collectAsState()
    val context=LocalContext.current
    val s=state.sensor
    var stop by remember { mutableStateOf(false) }
    LaunchedEffect(stop){ if(stop){ delay(4000);stop=false } }
    Column(Modifier.width(154.dp),horizontalAlignment=Alignment.CenterHorizontally){
        Label("BAROMETER",10,Frost)
        Label(if(s.altitudeValid) "${s.altitudeMeters} m" else "—",26,Pine)
        Label("${s.azimuthDeg}° ${s.cardinalDir}   ·   ${s.climbRateMpm} m/mnt",11)
        Spacer(Modifier.height(4.dp))
        Label(when {
            gps.isEnabled && gps.hasFix -> "GPS ±${gps.accuracyMeters} m"
            gps.isEnabled -> "GPS mencari"
            else -> "GPS nonaktif"
        },10,Ice)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Action(if(gps.isEnabled) "GPS off" else "GPS on",Track){
                if(!gps.isEnabled && !HikingGpsManager.hasFineLocationPermission(context)) onRequestLocation()
                else MonitorStateHolder.serviceRef?.toggleWatchGps()
            }
            Action(if(stop) "Yakin?" else "Akhiri",if(stop) Color(0xFFB52E42) else Track){
                if(stop) MonitorStateHolder.serviceRef?.stopSessionAndShutdown()
                stop=!stop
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

        drawLineSeries(hrData, Color(0xFF55E6AC))
        drawLineSeries(hrvData, Color(0xFFC4ABFF))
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
        Text("JATUH TERDETEKSI", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = Color.Yellow)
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
