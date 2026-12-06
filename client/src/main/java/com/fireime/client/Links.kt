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
import com.fireime.protocol.Packet
import com.fireime.protocol.Proto
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

interface LinkListener {
    fun onConnected(link: ClientLink)
    fun onLost(link: ClientLink)
    fun onMessage(link: ClientLink, msg: Msg)
}

/**
 * A session with one TV. Datagram based: every packet carries seq + session token, the
 * phone says Hello until it gets a Welcome, pings once a second and re-sends the Hello
 * whenever the daemon forgot it (restart). It never "closes" on its own: only [close].
 */
abstract class ClientLink(val sid: String, protected val listener: LinkListener) {
    abstract val transport: String
    @Volatile var closed = false
        protected set
    @Volatile var token = 0
        private set
    @Volatile var connected = false
        private set
    @Volatile private var lastRx = 0L
    private var seq = 0

    abstract fun start()
    protected abstract fun sendRaw(packet: ByteArray)
    abstract fun close()

    fun send(msg: Msg) {
        if (closed || (token == 0 && msg !is Msg.Hello)) return
        val p = synchronized(this) { seq = (seq + 1) and 0xFFFF; Packet.build(seq, token, msg) }
        sendRaw(p)
    }

    /** Called ~every 250 ms by the owner: hello until welcomed, keepalive, loss detection. */
    fun tick(now: Long) {
        if (closed) return
        if (token == 0) {
            sendHelloRaw()
        } else if (now - lastRx > 3500) {
            if (connected) { connected = false; listener.onLost(this) }
            token = 0
            sendHelloRaw()
        }
    }

    private var lastPing = 0L
    fun ping(now: Long) {
        if (token != 0 && now - lastPing >= 1000) { lastPing = now; send(Msg.Ping(System.nanoTime())) }
    }

    private fun sendHelloRaw() {
        val p = synchronized(this) { seq = (seq + 1) and 0xFFFF; Packet.build(seq, 0, Msg.Hello(Prefs.clientId, Prefs.name)) }
        sendRaw(p)
    }

    protected fun received(b: ByteArray, len: Int) {
        if (!Packet.valid(b, len)) return
        val m = Packet.message(b, len) ?: return
        lastRx = System.currentTimeMillis()
        if (m is Msg.Welcome) {
            if (m.player == 0) { token = 0; sendHelloRaw(); return } // daemon lost us
            token = Packet.token(b)
            if (!connected) { connected = true; listener.onConnected(this) }
        }
        listener.onMessage(this, m)
    }
}

/** Wi-Fi: plain UDP straight to the daemon, DSCP "expedited forwarding" for WMM voice priority. */
class UdpClientLink(sid: String, private val host: String, private val port: Int, listener: LinkListener) :
    ClientLink(sid, listener) {
    override val transport = "Wi-Fi"
    private val socket = DatagramSocket()
    private val out = LinkedBlockingQueue<ByteArray>()

    override fun start() {
        socket.trafficClass = 0xB8
        Thread({
            try {
                socket.connect(InetSocketAddress(host, port))
                while (!closed) {
                    val p = out.take()
                    if (p.isEmpty()) break
                    try { socket.send(DatagramPacket(p, p.size)) } catch (_: Exception) {}
                }
            } catch (_: Exception) {
            }
        }, "udp-tx").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
        Thread({
            val buf = ByteArray(512)
            while (!closed) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    received(buf, p.length)
                } catch (_: Exception) {
                    if (closed) break
                    Thread.sleep(50)
                }
            }
        }, "udp-rx").apply { isDaemon = true }.start()
    }

    override fun sendRaw(packet: ByteArray) { out.offer(packet) }

    override fun close() {
        if (closed) return
        send(Msg.Bye)
        closed = true
        out.offer(ByteArray(0))
        Thread { Thread.sleep(100); socket.close() }.start()
    }
}

/**
 * Bluetooth LE: the same packets written to the TV's GATT characteristic (forwarded to the
 * daemon by the TV app). Writes are serialized; stale gamepad states are dropped and mouse
 * deltas merged so the radio never falls behind.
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
    private val pending = ArrayDeque<ByteArray>()
    private var inFlight = false
    private var ready = false
    private val main = Handler(Looper.getMainLooper())

    override fun start() {
        main.post {
            gatt = if (Build.VERSION.SDK_INT >= 26) device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            else device.connectGatt(ctx, false, cb)
        }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (!g.requestMtu(185)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(pending) { ready = false; inFlight = false; pending.clear() }
                if (!closed) main.postDelayed({ if (!closed) g.connect() }, 1000)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(UUID.fromString(Proto.BLE_SERVICE)) ?: return
            rx = service.getCharacteristic(UUID.fromString(Proto.BLE_RX))
            val tx = service.getCharacteristic(UUID.fromString(Proto.BLE_TX)) ?: return
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(UUID.fromString(Proto.BLE_CCCD)) ?: return
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            else { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            synchronized(pending) { ready = true }
            pump()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            synchronized(pending) { inFlight = false }
            pump()
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { received(it, it.size) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            received(value, value.size)
        }
    }

    override fun sendRaw(packet: ByteArray) {
        if (closed) return
        synchronized(pending) {
            val type = packet.getOrNull(Packet.HEADER)?.toInt()
            if (type == Proto.T_GAMEPAD) pending.removeAll { it.getOrNull(Packet.HEADER)?.toInt() == Proto.T_GAMEPAD }
            pending.addLast(packet)
            while (pending.size > 48) pending.removeFirst()
        }
        pump()
    }

    @Suppress("DEPRECATION")
    private fun pump() {
        val g = gatt ?: return
        val c = rx ?: return
        val p: ByteArray
        synchronized(pending) {
            if (!ready || inFlight) return
            p = pending.removeFirstOrNull() ?: return
            inFlight = true
        }
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, p, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothGatt.GATT_SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                c.value = p
                g.writeCharacteristic(c)
            }
        } catch (e: Exception) { false }
        if (!ok) {
            synchronized(pending) { inFlight = false; pending.addFirst(p) }
            main.postDelayed({ pump() }, 5)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.post { try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {} }
    }
}
