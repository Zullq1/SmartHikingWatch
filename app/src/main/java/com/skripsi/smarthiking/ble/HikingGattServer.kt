package com.skripsi.smarthiking.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import com.skripsi.smarthiking.model.DashboardCommand
import com.skripsi.smarthiking.model.TelemetryPacket
import com.skripsi.smarthiking.model.WatchEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class HikingGattServer(
    private val context: Context,
    private val onCommandReceived: (DashboardCommand) -> Unit
) {
    companion object {
        private const val TAG = "HikingGattServer"

        val SERVICE_UUID: UUID = UUID.fromString("f000aa00-0451-4000-b000-000000000000")
        val TELEMETRY_CHAR_UUID: UUID = UUID.fromString("f000aa01-0451-4000-b000-000000000000")
        val EVENT_CHAR_UUID: UUID = UUID.fromString("f000aa02-0451-4000-b000-000000000000")
        val COMMAND_CHAR_UUID: UUID = UUID.fromString("f000aa03-0451-4000-b000-000000000000")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    private var telemetryCharacteristic: BluetoothGattCharacteristic? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null

    private val subscribedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private var lastTelemetryBytes: ByteArray = TelemetryPacket().toByteArray()
    private var lastEventBytes: ByteArray = byteArrayOf(WatchEvent.NONE.code)

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    fun startServer() {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.e(TAG, "Bluetooth tidak aktif")
            return
        }
        gattServer = bluetoothManager.openGattServer(context, gattCallback)
        setupService()
        startAdvertising()
    }

    fun stopServer() {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
            gattServer?.clearServices()
            gattServer?.close()
            subscribedDevices.clear()
            _isConnected.value = false
        } catch (e: Exception) {
            Log.e(TAG, "Gagal menghentikan GATT Server: ${e.message}")
        }
    }

    private fun setupService() {
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        telemetryCharacteristic = BluetoothGattCharacteristic(
            TELEMETRY_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(createCccdDescriptor())
        }

        eventCharacteristic = BluetoothGattCharacteristic(
            EVENT_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(createCccdDescriptor())
        }

        val commandCharacteristic = BluetoothGattCharacteristic(
            COMMAND_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        service.addCharacteristic(telemetryCharacteristic)
        service.addCharacteristic(eventCharacteristic)
        service.addCharacteristic(commandCharacteristic)

        gattServer?.addService(service)
    }

    private fun createCccdDescriptor(): BluetoothGattDescriptor {
        return BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
    }

    private fun startAdvertising() {
        advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: return

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()

        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        advertiser?.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
    }

    fun notifyTelemetry(packet: TelemetryPacket) {
        val bytes = packet.toByteArray()
        lastTelemetryBytes = bytes
        val char = telemetryCharacteristic ?: return
        broadcastNotification(char, bytes)
    }

    fun notifyWatchEvent(event: WatchEvent) {
        val bytes = byteArrayOf(event.code)
        lastEventBytes = bytes
        val char = eventCharacteristic ?: return
        broadcastNotification(char, bytes)
    }

    private fun broadcastNotification(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val server = gattServer ?: return
        if (subscribedDevices.isEmpty()) return

        subscribedDevices.values.forEach { device ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, characteristic, false, value)
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = value
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(device, characteristic, false)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.i(TAG, "BLE Advertising aktif untuk Smart Hiking Monitor")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "BLE Advertising gagal, kode error: $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    _isConnected.value = true
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    subscribedDevices.remove(device.address)
                    _isConnected.value = subscribedDevices.isNotEmpty()
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (descriptor.uuid == CCCD_UUID) {
                val isEnabling = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
                if (isEnabling) {
                    subscribedDevices[device.address] = device
                    _isConnected.value = true
                } else {
                    subscribedDevices.remove(device.address)
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val payload = when (characteristic.uuid) {
                TELEMETRY_CHAR_UUID -> lastTelemetryBytes
                EVENT_CHAR_UUID -> lastEventBytes
                else -> byteArrayOf()
            }
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, payload)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (characteristic.uuid == COMMAND_CHAR_UUID && value != null) {
                val cmd = DashboardCommand.fromBytes(value)
                onCommandReceived(cmd)
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }
    }
}
