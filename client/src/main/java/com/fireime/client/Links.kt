package com.fireime.client

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.fireime.protocol.Msg
import com.fireime.protocol.Proto
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

interface LinkListener {
    fun onConnected(link: ClientLink)
    fun onMessage(link: ClientLink, msg: Msg)
    fun onClosed(link: ClientLink)
}

abstract class ClientLink(val sid: String, protected val listener: LinkListener) {
    abstract val transport: String
    @Volatile var closed = false
        protected set
    abstract fun start()
    abstract fun send(msg: Msg)
    abstract fun close()

    protected fun hello() = Msg.Hello(Prefs.clientId, Prefs.name)
}

/** Wi-Fi link: one TCP socket, Nagle disabled, length-prefixed messages. */
class TcpClientLink(sid: String, private val host: String, private val port: Int, listener: LinkListener) :
    ClientLink(sid, listener) {
    override val transport = "Wi-Fi"
    private val queue = LinkedBlockingQueue<Msg>()
    private var socket: Socket? = null

    override fun start() {
        Thread({ run() }, "tcp-link").apply { isDaemon = true }.start()
    }

    private fun run() {
        try {
            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 3000)
            s.soTimeout = 8000
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            Msg.writeFramed(out, hello())
            Thread({
                try {
                    var lastPing = 0L
                    while (!closed) {
                        val m = queue.poll(500, TimeUnit.MILLISECONDS)
                        if (m != null) Msg.writeFramed(out, m)
                        val now = System.currentTimeMillis()
                        if (now - lastPing > 2000) { Msg.writeFramed(out, Msg.Ping(now)); lastPing = now }
                    }
                } catch (_: Exception) {
                }
                close()
            }, "tcp-link-w").apply { isDaemon = true }.start()
            val buf = ByteArray(Proto.MAX_MESSAGE)
            var welcomed = false
            while (!closed) {
                val m = Msg.readFramed(inp, buf) ?: continue
                if (m is Msg.Welcome && !welcomed) { welcomed = true; listener.onConnected(this) }
                listener.onMessage(this, m)
            }
        } catch (_: Exception) {
        }
        close()
    }

    override fun send(msg: Msg) { if (!closed) queue.offer(msg) }

    override fun close() {
        if (closed) return
        closed = true
        try { socket?.close() } catch (_: Exception) {}
        listener.onClosed(this)
    }
}

/**
 * Bluetooth LE link: GATT client writing to the server's RX characteristic, receiving
 * notifications on TX. Writes are serialized; stale gamepad states are dropped and
 * mouse movements merged so the radio never falls behind.
 */
@SuppressLint("MissingPermission")
class BleClientLink(
    sid: String,
    private val ctx: Context,
    private val device: BluetoothDevice,
    listener: LinkListener,
) : ClientLink(sid, listener) {
    override val transport = "Bluetooth"
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private val pending = ArrayDeque<Msg>()
    private var inFlight = false
    private var ready = false
    private val main = Handler(Looper.getMainLooper())
    private var welcomed = false

    override fun start() {
        main.post {
            gatt = if (Build.VERSION.SDK_INT >= 26) device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            else device.connectGatt(ctx, false, cb)
            main.postDelayed({ if (!welcomed) close() }, 12000)
        }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (!g.requestMtu(185)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                close()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(UUID.fromString(Proto.BLE_SERVICE)) ?: return close()
            rx = service.getCharacteristic(UUID.fromString(Proto.BLE_RX))
            val tx = service.getCharacteristic(UUID.fromString(Proto.BLE_TX)) ?: return close()
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(UUID.fromString(Proto.BLE_CCCD)) ?: return close()
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            synchronized(pending) { ready = true; pending.addFirst(hello()) }
            pump()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            synchronized(pending) { inFlight = false }
            pump()
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { received(it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            received(value)
        }
    }

    private fun received(value: ByteArray) {
        val m = Msg.decode(value) ?: return
        if (m is Msg.Welcome && !welcomed) { welcomed = true; listener.onConnected(this) }
        listener.onMessage(this, m)
    }

    override fun send(msg: Msg) {
        if (closed) return
        synchronized(pending) {
            when (msg) {
                is Msg.Gamepad -> pending.removeAll { it is Msg.Gamepad }
                is Msg.Mouse -> {
                    val last = pending.lastOrNull()
                    if (last is Msg.Mouse && last.buttons == msg.buttons) {
                        pending.removeLast()
                        pending.addLast(Msg.Mouse(msg.buttons, last.dx + msg.dx, last.dy + msg.dy,
                            last.wheel + msg.wheel, last.pan + msg.pan))
                        return@synchronized
                    }
                }
                else -> {}
            }
            pending.addLast(msg)
            while (pending.size > 64) pending.removeFirst()
        }
        pump()
    }

    @Suppress("DEPRECATION")
    private fun pump() {
        val g = gatt ?: return
        val c = rx ?: return
        val m: Msg
        synchronized(pending) {
            if (!ready || inFlight) return
            m = pending.removeFirstOrNull() ?: return
            inFlight = true
        }
        val bytes = m.encode()
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothGatt.GATT_SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                c.value = bytes
                g.writeCharacteristic(c)
            }
        } catch (e: Exception) { false }
        if (!ok) {
            synchronized(pending) { inFlight = false; pending.addFirst(m) }
            main.postDelayed({ pump() }, 8)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.post {
            try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
        }
        listener.onClosed(this)
    }
}
