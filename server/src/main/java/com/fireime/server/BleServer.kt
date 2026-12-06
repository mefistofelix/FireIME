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
import com.fireime.protocol.Msg
import com.fireime.protocol.Proto
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth LE transport: the Fire TV advertises a GATT service, phones connect to it
 * directly – no pairing/bonding required.
 */
@SuppressLint("MissingPermission")
class BleServer(private val ctx: Context) {
    private val tag = "FireIME.Ble"
    private val serviceUuid = UUID.fromString(Proto.BLE_SERVICE)
    private val rxUuid = UUID.fromString(Proto.BLE_RX)
    private val txUuid = UUID.fromString(Proto.BLE_TX)
    private val cccdUuid = UUID.fromString(Proto.BLE_CCCD)

    private var gatt: BluetoothGattServer? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private val links = ConcurrentHashMap<String, BleLink>()

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Hub.bleStatus = "attivo, visibile come \"${adapterName()}\""
        }
        override fun onStartFailure(errorCode: Int) {
            Hub.bleStatus = "advertising fallito (codice $errorCode)"
        }
    }

    private fun adapterName(): String = try {
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.name ?: "?"
    } catch (e: SecurityException) { "?" }

    fun start() {
        try {
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter
            if (adapter == null || !adapter.isEnabled) { Hub.bleStatus = "Bluetooth spento o assente"; return }
            val advertiser = adapter.bluetoothLeAdvertiser
            if (advertiser == null) { Hub.bleStatus = "questo dispositivo non supporta l'advertising BLE"; return }

            val server = manager.openGattServer(ctx, callback) ?: run { Hub.bleStatus = "GATT server non disponibile"; return }
            gatt = server
            val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val rx = BluetoothGattCharacteristic(
                rxUuid,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            tx = BluetoothGattCharacteristic(
                txUuid,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            tx.addDescriptor(BluetoothGattDescriptor(cccdUuid,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            service.addCharacteristic(rx)
            service.addCharacteristic(tx)
            server.addService(service)

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            val sidBytes = Hub.shortId.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val data = AdvertiseData.Builder()
                .addServiceUuid(ParcelUuid(serviceUuid))
                .addManufacturerData(Proto.BLE_MANUFACTURER_ID, sidBytes)
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build()
            val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(true).build()
            Hub.bleStatus = "avvio advertising…"
            advertiser.startAdvertising(settings, data, scanResponse, advCallback)
        } catch (e: Exception) {
            Log.w(tag, "ble start", e)
            Hub.bleStatus = "errore: ${e.message}"
        }
    }

    fun stop() {
        try {
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback)
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                links.getOrPut(device.address) { BleLink(device).also { it.start() } }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                links.remove(device.address)?.closed()
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (characteristic.uuid != rxUuid || value == null) return
            val link = links.getOrPut(device.address) { BleLink(device).also { it.start() } }
            Msg.decode(value)?.let { link.received(it) }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            links[device.address]?.notifications = value?.firstOrNull()?.toInt() == 1
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0, 0))
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            links[device.address]?.notified()
        }
    }

    private inner class BleLink(private val device: BluetoothDevice) : Link {
        override val transport = "Bluetooth"
        override val address: String = device.address
        @Volatile var notifications = false
        @Volatile private var open = true
        @Volatile private var player: Player? = null
        private val queue = LinkedBlockingQueue<Msg>()
        private val sent = java.util.concurrent.Semaphore(1)

        fun start() {
            Thread({ writeLoop() }, "ble-w-$address").apply { isDaemon = true }.start()
        }

        fun received(m: Msg) {
            val p = player
            when {
                m is Msg.Hello -> player = Hub.onHello(this, m)
                m is Msg.Bye -> close()
                p != null -> Hub.onMessage(this, p, m)
            }
        }

        override fun send(msg: Msg) { if (open) queue.offer(msg) }

        fun notified() { sent.release() }

        @Suppress("DEPRECATION")
        private fun writeLoop() {
            while (open) {
                val m = queue.poll(1, TimeUnit.SECONDS) ?: continue
                val server = gatt ?: break
                if (!notifications) {
                    // Wait briefly for the client to subscribe (Welcome is sent right after Hello).
                    var waited = 0
                    while (!notifications && waited < 3000 && open) { Thread.sleep(50); waited += 50 }
                    if (!notifications) continue
                }
                sent.tryAcquire(200, TimeUnit.MILLISECONDS)
                val bytes = m.encode()
                try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        server.notifyCharacteristicChanged(device, tx, false, bytes)
                    } else {
                        tx.value = bytes
                        server.notifyCharacteristicChanged(device, tx, false)
                    }
                } catch (e: Exception) {
                    Log.w(tag, "notify: $e")
                }
            }
        }

        fun closed() {
            open = false
            Hub.onLinkClosed(this, player)
        }

        override fun close() {
            try { gatt?.cancelConnection(device) } catch (_: Exception) {}
        }
    }
}
