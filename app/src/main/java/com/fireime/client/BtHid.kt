package com.fireime.client

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.RequiresApi
import com.fireime.protocol.Msg
import com.fireime.protocol.Pad
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executor

/**
 * The phone as a standard Bluetooth HID device (keyboard + consumer keys + mouse + gamepad).
 * The Fire TV sees it like any Bluetooth controller: no app, no ADB, no developer options.
 * Pairing is done once from the TV's Bluetooth settings; afterwards the phone reconnects itself.
 */
@SuppressLint("MissingPermission")
object BtHid {
    private const val TAG = "FireIME.BtHid"
    private const val ID_KB = 1
    private const val ID_CONSUMER = 2
    private const val ID_MOUSE = 3
    private const val ID_PAD = 4

    private lateinit var ctx: Context
    private val thread = HandlerThread("bt-hid").apply { start(); priority = Thread.MAX_PRIORITY }
    private val h = Handler(thread.looper)
    private val exec = Executor { h.post(it) }

    @Volatile private var hid: BluetoothHidDevice? = null
    @Volatile var registered = false
        private set
    /** TV currently connected to this phone as HID host. */
    val host = MutableStateFlow<BluetoothDevice?>(null)
    val status = MutableStateFlow("")
    @Volatile private var want: BluetoothDevice? = null
    private var proxyRequested = false
    var onChange: (() -> Unit)? = null

    val supported get() = Build.VERSION.SDK_INT >= 28

    /** Called with a newly bonded device (e.g. the TV just paired us from the FireIME TV app). */
    var onBonded: ((BluetoothDevice) -> Unit)? = null

    fun init(c: Context) {
        ctx = c
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, i: android.content.Intent) {
                if (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) != BluetoothDevice.BOND_BONDED) return
                @Suppress("DEPRECATION")
                val d: BluetoothDevice = (if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return
                // Remember it as a TV host so bondedTvs() lists it even if its name/class look generic.
                if (d.bluetoothClass?.majorDeviceClass != BluetoothClass.Device.Major.AUDIO_VIDEO &&
                    (d.name ?: "").let { !it.contains("tv", true) && !it.contains("fire", true) }) return
                Prefs.addBtHost(d.address)
                onBonded?.invoke(d)
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            c, r, android.content.IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
    }

    fun adapter(): BluetoothAdapter? = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    /** Registers the HID app (idempotent). Needs BLUETOOTH_CONNECT and Bluetooth on. */
    fun start() {
        if (!Prefs.useBt) { status.value = "Bluetooth disattivato in FireIME"; return }
        if (!supported) { status.value = "Questo telefono non supporta il Bluetooth HID (serve Android 9+)"; return }
        if (hid != null) { if (!regRequested && Build.VERSION.SDK_INT >= 28) register(); return }
        if (proxyRequested || !Conn.hasBlePermission()) return
        val a = adapter() ?: run { status.value = "Bluetooth non disponibile"; return }
        if (!a.isEnabled) { status.value = "Bluetooth spento"; return }
        proxyRequested = a.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                hid = proxy as BluetoothHidDevice
                if (Prefs.useBt) register()
            }

            override fun onServiceDisconnected(profile: Int) {
                hid = null; registered = false; regRequested = false; proxyRequested = false; host.value = null
                status.value = "Bluetooth spento"
                onChange?.invoke()
            }
        }, BluetoothProfile.HID_DEVICE)
        if (!proxyRequested) status.value = "Bluetooth HID non supportato da questo telefono"
    }

    /** Bluetooth switched off in FireIME: leave the TV and stop being a controller. */
    fun stop() {
        want = null
        val p = hid
        if (p != null && Build.VERSION.SDK_INT >= 28) {
            try { host.value?.let { p.disconnect(it) } } catch (_: Exception) {}
            try { p.unregisterApp() } catch (_: Exception) {}
        }
        regRequested = false; registered = false; host.value = null
        status.value = "Bluetooth disattivato in FireIME"
        onChange?.invoke()
    }

    @Volatile private var regRequested = false

    @RequiresApi(28)
    private fun register() {
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "FireIME", "FireIME: telefono come joypad, mouse e tastiera", "FireIME",
            BluetoothHidDevice.SUBCLASS1_COMBO, DESCRIPTOR,
        )
        val ok = try { hid?.registerApp(sdp, null, null, exec, callback) ?: false } catch (e: Exception) { Log.w(TAG, "registerApp: $e"); false }
        regRequested = ok
        status.value = if (ok) "Pronto" else "Bluetooth HID occupato da un'altra app"
    }

    @get:RequiresApi(28)
    private val callback by lazy { makeCallback() }

    @RequiresApi(28)
    private fun makeCallback() = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            this@BtHid.registered = registered
            if (!registered) regRequested = false
            if (registered) {
                status.value = "Pronto"
                val d = want ?: pluggedDevice
                if (d != null && host.value == null) try { hid?.connect(d) } catch (_: Exception) {}
            } else host.value = null
            onChange?.invoke()
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host.value = device
                    Prefs.addBtHost(device.address)
                }
                BluetoothProfile.STATE_DISCONNECTED -> if (host.value?.address == device.address) host.value = null
            }
            onChange?.invoke()
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val r = last[id.toInt()] ?: ByteArray(sizeOf(id.toInt()))
            try { hid?.replyReport(device, type, id, r) } catch (_: Exception) {}
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            try { hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS) } catch (_: Exception) {}
        }
    }

    fun connect(d: BluetoothDevice) {
        if (!Prefs.useBt) return
        want = d
        h.post {
            val p = hid ?: return@post
            if (!registered) return@post
            val cur = host.value
            if (cur?.address == d.address) return@post
            try {
                if (cur != null) p.disconnect(cur)
                p.connect(d)
            } catch (e: Exception) { Log.w(TAG, "connect: $e") }
        }
    }

    fun disconnect() {
        want = null
        h.post { host.value?.let { try { hid?.disconnect(it) } catch (_: Exception) {} } }
    }

    // ---------------------------------------------------------------- devices

    /** Bonded devices that look like a TV (or already acted as our HID host). */
    fun bondedTvs(): List<BluetoothDevice> {
        val a = adapter() ?: return emptyList()
        if (!Conn.hasBlePermission() || !a.isEnabled) return emptyList()
        val known = Prefs.btHosts
        return try {
            a.bondedDevices.filter { d ->
                val name = d.name ?: ""
                d.address in known ||
                    d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO &&
                    (name.contains("tv", true) || name.contains("fire", true)) ||
                    name.contains("Fire TV", true)
            }
        } catch (_: Exception) { emptyList() }
    }

    fun phoneName(): String = try { adapter()?.name ?: Prefs.name } catch (_: Exception) { Prefs.name }

    // ---------------------------------------------------------------- reports

    private val last = HashMap<Int, ByteArray>()

    private fun sizeOf(id: Int) = when (id) { ID_KB -> 8; ID_CONSUMER -> 2; ID_MOUSE -> 7; else -> 15 }

    /** Sends an input message as a HID report; false if no TV is connected over Bluetooth HID. */
    fun send(msg: Msg): Boolean {
        val d = host.value ?: return false
        if (Build.VERSION.SDK_INT < 28) return false
        val (id, r) = when (msg) {
            is Msg.Keyboard -> ID_KB to ByteArray(8).also { r ->
                r[0] = msg.modifiers.toByte()
                for (i in 0 until 6) r[2 + i] = (msg.keys.getOrNull(i) ?: 0).toByte()
            }
            is Msg.Consumer -> ID_CONSUMER to byteArrayOf(msg.usage.toByte(), (msg.usage shr 8).toByte())
            is Msg.Mouse -> ID_MOUSE to ByteArray(7).also { r ->
                r[0] = (msg.buttons and 0x1F).toByte()
                put16(r, 1, msg.dx.coerceIn(-32767, 32767)); put16(r, 3, msg.dy.coerceIn(-32767, 32767))
                r[5] = msg.wheel.coerceIn(-127, 127).toByte(); r[6] = msg.pan.coerceIn(-127, 127).toByte()
            }
            is Msg.Gamepad -> ID_PAD to padReport(msg)
            else -> return false
        }
        h.post {
            last[id] = r
            try { hid?.sendReport(d, id, r) } catch (_: Exception) {}
        }
        return true
    }

    private fun put16(r: ByteArray, o: Int, v: Int) { r[o] = v.toByte(); r[o + 1] = (v shr 8).toByte() }

    /**
     * Gamepad report: 16 buttons, hat, X Y Z Rz (sticks), brake/gas (triggers).
     * Button n maps in Linux to BTN_GAMEPAD+n-1: 1 A, 2 B, 4 X, 5 Y, 7 TL, 8 TR, 9 TL2, 10 TR2,
     * 11 SELECT, 12 START, 13 MODE, 14 THUMBL, 15 THUMBR.
     */
    private fun padReport(m: Msg.Gamepad): ByteArray {
        val b = m.buttons
        var bits = 0
        fun map(flag: Int, n: Int) { if (b and flag != 0) bits = bits or (1 shl (n - 1)) }
        map(Pad.A, 1); map(Pad.B, 2); map(Pad.X, 4); map(Pad.Y, 5); map(Pad.L1, 7); map(Pad.R1, 8)
        map(Pad.SELECT, 11); map(Pad.START, 12); map(Pad.HOME, 13); map(Pad.L3, 14); map(Pad.R3, 15)
        if (m.lt > Pad.TRIGGER_MAX / 2) bits = bits or (1 shl 8)
        if (m.rt > Pad.TRIGGER_MAX / 2) bits = bits or (1 shl 9)
        val up = b and Pad.UP != 0; val down = b and Pad.DOWN != 0
        val left = b and Pad.LEFT != 0; val right = b and Pad.RIGHT != 0
        val hat = when {
            up && right -> 1; down && right -> 3; down && left -> 5; up && left -> 7
            up -> 0; right -> 2; down -> 4; left -> 6; else -> 8
        }
        val r = ByteArray(15)
        put16(r, 0, bits)
        r[2] = hat.toByte()
        put16(r, 3, m.lx.coerceIn(-32767, 32767)); put16(r, 5, m.ly.coerceIn(-32767, 32767))
        put16(r, 7, m.rx.coerceIn(-32767, 32767)); put16(r, 9, m.ry.coerceIn(-32767, 32767))
        put16(r, 11, m.lt.coerceIn(0, Pad.TRIGGER_MAX)); put16(r, 13, m.rt.coerceIn(0, Pad.TRIGGER_MAX))
        return r
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val DESCRIPTOR = bytes(
        // ---- keyboard (report 1)
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, ID_KB,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91, 0x02,
        0x95, 0x01, 0x75, 0x03, 0x91, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x05, 0x07, 0x19, 0x00, 0x2A, 0xFF, 0x00, 0x81, 0x00,
        0xC0,
        // ---- consumer control (report 2)
        0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, ID_CONSUMER,
        0x15, 0x00, 0x26, 0xFF, 0x03, 0x19, 0x00, 0x2A, 0xFF, 0x03, 0x75, 0x10, 0x95, 0x01, 0x81, 0x00,
        0xC0,
        // ---- mouse (report 3)
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, ID_MOUSE, 0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01, 0x95, 0x05, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x03, 0x81, 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x02, 0x81, 0x06,
        0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
        0x05, 0x0C, 0x0A, 0x38, 0x02, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
        0xC0, 0xC0,
        // ---- gamepad (report 4)
        0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0x85, ID_PAD,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x10, 0x81, 0x02,
        0x05, 0x01, 0x09, 0x39, 0x15, 0x00, 0x25, 0x07, 0x35, 0x00, 0x46, 0x3B, 0x01, 0x65, 0x14,
        0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
        0x65, 0x00, 0x45, 0x00, 0x75, 0x04, 0x95, 0x01, 0x81, 0x01,
        0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35, 0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F,
        0x75, 0x10, 0x95, 0x04, 0x81, 0x02,
        0x05, 0x02, 0x09, 0xC5, 0x09, 0xC4, 0x15, 0x00, 0x26, 0xFF, 0x03, 0x75, 0x10, 0x95, 0x02, 0x81, 0x02,
        0xC0,
    )
}
