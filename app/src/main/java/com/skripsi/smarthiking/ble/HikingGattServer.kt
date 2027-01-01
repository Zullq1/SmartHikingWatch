package com.skripsi.smarthiking.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

@SuppressLint("MissingPermission")
class HikingGattServer(
    private val context: Context,
    private val onConnectionChanged: (Boolean, Long?) -> Unit,
    private val onDashboardCommand: (ikp: Int, statusCode: Int, triggerHaptic: Boolean, isResting: Boolean) -> Unit,
    private val onAdvStatusChanged: (String) -> Unit = {},
    private val onStopSessionRequested: () -> Unit = {}
) {
    companion object {
        val SERVICE_UUID: UUID        = UUID.fromString("f000aa00-0451-4000-b000-000000000000")
        val CHAR_TELEMETRY_UUID: UUID = UUID.fromString("f000aa01-0451-4000-b000-000000000000")
        val CHAR_EVENT_UUID: UUID     = UUID.fromString("f000aa02-0451-4000-b000-000000000000")
        val CHAR_COMMAND_UUID: UUID   = UUID.fromString("f000aa03-0451-4000-b000-000000000000")
        val CHAR_GPS_UUID: UUID       = UUID.fromString("f000aa04-0451-4000-b000-000000000000")
        val CCCD_UUID: UUID           = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null

    private var telemetryChar: BluetoothGattCharacteristic? = null
    private var eventChar: BluetoothGattCharacteristic? = null
    private var gpsChar: BluetoothGattCharacteristic? = null
    private var pendingSession: Long? = null
    private var pendingDevice: BluetoothDevice? = null
    private var telemetryEnabled = false
    private var eventsEnabled = false
    @Volatile private var connectedDevice: BluetoothDevice? = null

    fun start() {
        if (adapter == null || !adapter.isEnabled) {
            onAdvStatusChanged("BT MATI")
            return
        }

        try {
            gattServer = bluetoothManager.openGattServer(context, gattCallback)
            if (gattServer == null) {
                onAdvStatusChanged("GATT NULL")
                return
            }

            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            telemetryChar = BluetoothGattCharacteristic(
                CHAR_TELEMETRY_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                    )
                )
            }

            eventChar = BluetoothGattCharacteristic(
                CHAR_EVENT_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                    )
                )
            }

            val commandChar = BluetoothGattCharacteristic(
                CHAR_COMMAND_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )

            gpsChar = BluetoothGattCharacteristic(
                CHAR_GPS_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                    )
                )
            }

            service.addCharacteristic(telemetryChar)
            service.addCharacteristic(eventChar)
            service.addCharacteristic(commandChar)
            service.addCharacteristic(gpsChar)
            gattServer?.addService(service)

            Handler(Looper.getMainLooper()).postDelayed({
                startAdvertising()
            }, 350L)
        } catch (_: SecurityException) {
            onAdvStatusChanged("IZIN BLE DITOLAK")
        } catch (_: Exception) {
            onAdvStatusChanged("GATT ERR")
        }
    }

    private fun startAdvertising() {
        try {
            advertiser = adapter?.bluetoothLeAdvertiser
            if (advertiser == null) {
                onAdvStatusChanged("NO ADV")
                return
            }

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(0)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .build()

            val advertiseData = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()

            val scanResponse = AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()

            advertiser?.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
        } catch (_: SecurityException) {
            onAdvStatusChanged("IZIN ADV DITOLAK")
        } catch (_: Exception) {
            onAdvStatusChanged("ADV FAIL")
        }
    }

    fun stop() {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
            gattServer?.close()
        } catch (_: Exception) {
        }
        connectedDevice = null
        onConnectionChanged(false, null)
    }

    fun sendTelemetry(payload16Bytes: ByteArray) {
        val device = connectedDevice ?: return
        val char = telemetryChar ?: return
        notifyCharacteristic(device, char, payload16Bytes)
    }

    fun sendTiming(payload: ByteArray) {
        val device = connectedDevice ?: return
        val char = eventChar ?: return
        notifyCharacteristic(device, char, payload)
    }

    fun sendEvent(eventCode: Byte) {
        val device = connectedDevice ?: return
        val char = eventChar ?: return
        notifyCharacteristic(device, char, byteArrayOf(eventCode))
    }

    fun sendGps(payload12Bytes: ByteArray) {
        val device = connectedDevice ?: return
        val char = gpsChar ?: return
        notifyCharacteristic(device, char, payload12Bytes)
    }

    private fun notifyCharacteristic(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gattServer?.notifyCharacteristicChanged(device, characteristic, false, payload)
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = payload
                @Suppress("DEPRECATION")
                gattServer?.notifyCharacteristicChanged(device, characteristic, false)
            }
        } catch (_: Exception) {
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            onAdvStatusChanged("ADV OK")
        }

        override fun onStartFailure(errorCode: Int) {
            onAdvStatusChanged("ADV ERR:$errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        @Synchronized
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (pendingDevice == device) {
                    pendingSession = null
                    pendingDevice = null
                }
                if (connectedDevice?.address == device.address) {
                    telemetryEnabled = false
                    eventsEnabled = false
                    connectedDevice = null
                    onConnectionChanged(false, null)
                }
            }
        }

        @Synchronized
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (descriptor.uuid != CCCD_UUID || preparedWrite || offset != 0) return
            val id = descriptor.characteristic.uuid
            if (id != CHAR_TELEMETRY_UUID && id != CHAR_EVENT_UUID) return
            if (connectedDevice != null && connectedDevice != device) return
            val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (!enabled && !value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)) return
            val wasReady = telemetryEnabled && eventsEnabled
            connectedDevice = device
            if (id == CHAR_TELEMETRY_UUID) telemetryEnabled = enabled else eventsEnabled = enabled
            val ready = telemetryEnabled && eventsEnabled
            if (wasReady != ready) onConnectionChanged(ready, pendingSession.takeIf { pendingDevice == device })
            if (!telemetryEnabled && !eventsEnabled) connectedDevice = null
        }

        @Synchronized
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }

            if (preparedWrite || offset != 0 || characteristic.uuid != CHAR_COMMAND_UUID) return
            // SH + reserved zero + 48-bit little-endian session creation timestamp.
            if (value.size == 9 && value[0].toInt() == 83 && value[1].toInt() == 72 && value[2].toInt() == 0) {
                if (connectedDevice != null && connectedDevice != device) return
                pendingDevice = device
                pendingSession = (3..8).fold(0L) { id, i ->
                    id or ((value[i].toLong() and 255L) shl (8 * (i - 3)))
                }
                return
            }
            if (value.size == 3 && connectedDevice == device) {
                val ikp = value[0].toInt() and 0xFF
                val statusCode = value[1].toInt() and 0xFF
                val flags = value[2].toInt() and 0xFF
                val triggerHaptic = (flags and 0x01) != 0
                val isResting = (flags and 0x02) != 0
                val stopSession = (flags and 0x04) != 0

                if (stopSession) {
                    onStopSessionRequested()
                } else {
                    onDashboardCommand(ikp, statusCode, triggerHaptic, isResting)
                }
            }
        }
    }
}
