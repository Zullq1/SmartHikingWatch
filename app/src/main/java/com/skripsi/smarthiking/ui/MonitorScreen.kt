package com.skripsi.smarthiking.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.*
import com.skripsi.smarthiking.model.ClimberStatus
import com.skripsi.smarthiking.model.DashboardCommand
import com.skripsi.smarthiking.model.TelemetryPacket
import com.skripsi.smarthiking.model.WatchEvent
import kotlinx.coroutines.delay

@Composable
fun MonitorScreen(
    telemetry: TelemetryPacket,
    dashboard: DashboardCommand,
    isConnected: Boolean,
    onSendEvent: (WatchEvent) -> Unit
) {
    var sosConfirmPending by remember { mutableStateOf(false) }

    LaunchedEffect(sosConfirmPending) {
        if (sosConfirmPending) {
            delay(4000L)
            sosConfirmPending = false
        }
    }

    val backgroundColor = when (dashboard.status) {
        ClimberStatus.KRITIS -> Color(0xFF7F0000)
        ClimberStatus.WASPADA -> Color(0xFF4E2A00)
        else -> Color.Black
    }

    val statusColor = when (dashboard.status) {
        ClimberStatus.PRIMA -> Color(0xFF00E676)
        ClimberStatus.BAIK -> Color(0xFF40C4FF)
        ClimberStatus.WASPADA -> Color(0xFFFFAB40)
        ClimberStatus.KRITIS -> Color(0xFFFF5252)
    }

    Scaffold(
        timeText = { TimeText() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundColor)
                .padding(horizontal = 14.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(if (isConnected) Color(0xFF00E676) else Color.Gray, CircleShape)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "${telemetry.altitudeMeters} mdpl • ${telemetry.batteryPercent}%",
                    fontSize = 11.sp,
                    color = Color.LightGray
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "IKP ${dashboard.ikpScore}",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = dashboard.status.label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                MetricItem(label = "HR", value = if (telemetry.heartRate > 0) "${telemetry.heartRate}" else "--", unit = "bpm")
                MetricItem(label = "HRV", value = if (telemetry.hrvRmssd > 0) "${telemetry.hrvRmssd}" else "--", unit = "ms")
                MetricItem(label = "SpO2", value = if (telemetry.spo2 > 0) "${telemetry.spo2}%" else "--", unit = "")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { onSendEvent(WatchEvent.REST_CHECKPOINT_TOGGLE) },
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (dashboard.isRestingConfirmed) Color(0xFF0277BD) else Color(0xFF263238)
                    )
                ) {
                    Text(
                        text = if (dashboard.isRestingConfirmed) "Lanjut" else "Pos",
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }

                Button(
                    onClick = {
                        if (!sosConfirmPending) {
                            sosConfirmPending = true
                        } else {
                            sosConfirmPending = false
                            onSendEvent(WatchEvent.SOS_TRIGGERED)
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (sosConfirmPending) Color(0xFFFF1744) else Color(0xFFB71C1C)
                    )
                ) {
                    Text(
                        text = if (sosConfirmPending) "KIRIM?" else "SOS",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricItem(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, fontSize = 10.sp, color = Color.LightGray)
        Text(text = value, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
        if (unit.isNotEmpty()) {
            Text(text = unit, fontSize = 9.sp, color = Color.Gray)
        }
    }
}
