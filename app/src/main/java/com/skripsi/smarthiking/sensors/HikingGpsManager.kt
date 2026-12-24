package com.skripsi.smarthiking.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

data class WatchGpsState(
    val isEnabled: Boolean = false,
    val hasFix: Boolean = false,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val altitudeMeters: Int = 0,
    val accuracyMeters: Int = 0,
    val lastFixTimeMs: Long = 0L,
    val statusLabel: String = "OFF"
) {
    /**
     * Paket BLE 12 byte (Little Endian) untuk karakteristik f000aa04:
     * Byte 0-3  : int32  latitude * 1e7
     * Byte 4-7  : int32  longitude * 1e7
     * Byte 8-9  : int16  elevasi GPS (meter)
     * Byte 10   : uint8  akurasi horizontal (meter, 0-255)
     * Byte 11   : uint8  flags (0x01 = fix valid, 0x02 = GPS aktif)
     */
    fun to12BytePacket(): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt((latitude * 10_000_000.0).roundToInt())
        buf.putInt((longitude * 10_000_000.0).roundToInt())
        buf.putShort(altitudeMeters.coerceIn(-1000, 12000).toShort())
        buf.put(accuracyMeters.coerceIn(0, 255).toByte())
        val flags = (if (hasFix) 0x01 else 0x00) or (if (isEnabled) 0x02 else 0x00)
        buf.put(flags.toByte())
        return buf.array()
    }
}

object WatchGpsStateHolder {
    private val _state = MutableStateFlow(WatchGpsState())
    val state: StateFlow<WatchGpsState> = _state.asStateFlow()

    fun update(transform: (WatchGpsState) -> WatchGpsState) {
        _state.value = transform(_state.value)
    }

    fun reset() {
        _state.value = WatchGpsState()
    }
}

class HikingGpsManager(
    private val context: Context,
    private val onLocationUpdated: (WatchGpsState) -> Unit
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isRunning = false

    companion object {
        private const val GPS_INTERVAL_MS = 15_000L
        private const val GPS_MIN_DISTANCE_M = 10f

        fun hasAnyLocationPermission(context: Context): Boolean {
            val fine = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            return fine || coarse
        }

        fun hasFineLocationPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val alt = if (location.hasAltitude()) location.altitude.roundToInt() else 0
            val acc = if (location.hasAccuracy()) location.accuracy.roundToInt().coerceIn(0, 255) else 255
            val updated = WatchGpsState(
                isEnabled = true,
                hasFix = true,
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = alt,
                accuracyMeters = acc,
                lastFixTimeMs = System.currentTimeMillis(),
                statusLabel = "±${acc}m"
            )
            WatchGpsStateHolder.update { updated }
            onLocationUpdated(updated)
        }

        override fun onProviderEnabled(provider: String) {
            if (isRunning && !WatchGpsStateHolder.state.value.hasFix) {
                WatchGpsStateHolder.update { it.copy(statusLabel = "CARI") }
            }
        }

        override fun onProviderDisabled(provider: String) {
            if (provider == LocationManager.GPS_PROVIDER) {
                WatchGpsStateHolder.update { it.copy(hasFix = false, statusLabel = "MATI") }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    @SuppressLint("MissingPermission")
    fun start() {
        mainHandler.post {
            if (isRunning) return@post

            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)) {
                WatchGpsStateHolder.update { it.copy(isEnabled = false, hasFix = false, statusLabel = "NO GPS") }
                return@post
            }

            if (!hasFineLocationPermission(context)) {
                WatchGpsStateHolder.update { it.copy(isEnabled = false, hasFix = false, statusLabel = "IZIN") }
                return@post
            }

            val providerOn = try {
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            } catch (_: Exception) {
                false
            }

            if (!providerOn) {
                WatchGpsStateHolder.update { it.copy(isEnabled = false, hasFix = false, statusLabel = "MATI") }
                return@post
            }

            try {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    GPS_INTERVAL_MS,
                    GPS_MIN_DISTANCE_M,
                    locationListener,
                    Looper.getMainLooper()
                )
                isRunning = true
                WatchGpsStateHolder.update {
                    it.copy(isEnabled = true, hasFix = false, statusLabel = "CARI")
                }

                // Pakai koordinat terakhir hanya jika umurnya <= 2 menit agar tidak basi
                val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                if (last != null && (System.currentTimeMillis() - last.time) <= 120_000L) {
                    locationListener.onLocationChanged(last)
                }
            } catch (_: SecurityException) {
                isRunning = false
                WatchGpsStateHolder.update { it.copy(isEnabled = false, hasFix = false, statusLabel = "IZIN") }
            } catch (_: Exception) {
                isRunning = false
                WatchGpsStateHolder.update { it.copy(isEnabled = false, hasFix = false, statusLabel = "ERR") }
            }
        }
    }

    fun stop() {
        mainHandler.post {
            if (isRunning) {
                try {
                    locationManager.removeUpdates(locationListener)
                } catch (_: Exception) {
                }
                isRunning = false
            }
            WatchGpsStateHolder.update {
                it.copy(isEnabled = false, hasFix = false, statusLabel = "OFF")
            }
        }
    }
}
