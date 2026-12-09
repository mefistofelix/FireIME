package com.fireime.server

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import com.fireime.protocol.Proto
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth LE transport. Phones connect to a GATT service (no pairing) and write the very
 * same packets they would send over Wi-Fi; each BLE phone gets a loopback UDP socket to the
 * native daemon, which answers (welcome, rumble) on that socket.
 */
@SuppressLint("MissingPermission")
class BleServer(private val ctx: Context) {
    private val tag = "FireIME.Ble"
    private val serviceUuid = UUID.fromString(Proto.BLE_SERVICE)
    private val rxUuid = UUID.fromString(Proto.BLE_RX)
    private val txUuid = UUID.fromString(Proto.BLE_TX)
    private val cccdUuid = UUID.fromString(Proto.BLE_CCCD)

    @Volatile var status = "spento"; private set
    private var gatt: BluetoothGattServer? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private val links = ConcurrentHashMap<String, Link>()

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) { status = "attivo" }
        override fun onStartFailure(errorCode: Int) { status = "advertising fallito ($errorCode)" }
    }

    fun start(sid: String) {
        try {
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter
            if (adapter == null || !adapter.isEnabled) { status = "Bluetooth spento o assente"; return }
            val advertiser = adapter.bluetoothLeAdvertiser ?: run { status = "advertising BLE non supportato"; return }
            val server = manager.openGattServer(ctx, callback) ?: run { status = "GATT non disponibile"; return }
            gatt = server
            val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(BluetoothGattCharacteristic(rxUuid,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE))
            tx = BluetoothGattCharacteristic(txUuid,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ)
            tx.addDescriptor(BluetoothGattDescriptor(cccdUuid,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            service.addCharacteristic(tx)
            server.addService(service)

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true).setTimeout(0).build()
            val sidBytes = sid.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val data = AdvertiseData.Builder()
                .addServiceUuid(ParcelUuid(serviceUuid))
                .addManufacturerData(Proto.BLE_MANUFACTURER_ID, sidBytes)
                .setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build()
            val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(true).build()
            status = "avvio…"
            advertiser.startAdvertising(settings, data, scanResponse, advCallback)
        } catch (e: Exception) {
            Log.w(tag, "ble start", e)
            status = "errore: ${e.message}"
        }
    }

    fun stop() {
        try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback)
            gatt?.close()
        } catch (_: Exception) {}
        links.values.forEach { it.close() }
        links.clear()
        gatt = null
        status = "spento"
    }

    private fun link(device: BluetoothDevice) = links.getOrPut(device.address) { Link(device) }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) links.remove(device.address)?.close()
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (characteristic.uuid == rxUuid && value != null) link(device).forward(value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            link(device)
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0, 0))
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }
    }

    /** One BLE phone <-> one loopback UDP socket to the daemon. */
    private inner class Link(private val device: BluetoothDevice) {
        private val socket = DatagramSocket()
        private val daemon = InetAddress.getByName("127.0.0.1")
        @Volatile private var open = true

        init {
            Thread({
                val buf = ByteArray(512)
                while (open) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        socket.receive(p)
                        notify(buf.copyOf(p.length))
                    } catch (_: Exception) {
                        if (!open) break
                    }
                }
            }, "ble-${device.address}").apply { isDaemon = true }.start()
        }

        fun forward(packet: ByteArray) {
            try { socket.send(DatagramPacket(packet, packet.size, daemon, Daemon.INPUT_PORT)) } catch (_: Exception) {}
        }

        @Suppress("DEPRECATION")
        private fun notify(bytes: ByteArray) {
            val server = gatt ?: return
            try {
                if (Build.VERSION.SDK_INT >= 33) server.notifyCharacteristicChanged(device, tx, false, bytes)
                else { tx.value = bytes; server.notifyCharacteristicChanged(device, tx, false) }
            } catch (e: Exception) { Log.w(tag, "notify: $e") }
        }

        fun close() {
            open = false
            socket.close()
        }
    }
}
