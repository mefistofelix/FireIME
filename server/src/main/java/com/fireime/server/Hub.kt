package com.fireime.server

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.util.Log
import com.fireime.protocol.Msg
import com.fireime.protocol.Pad
import com.fireime.protocol.Proto
import com.fireime.server.helper.HidDescriptors
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

/** A transport connection to one phone (TCP socket or BLE GATT client). */
interface Link {
    val transport: String
    val address: String
    fun send(msg: Msg)
    fun close()
}

/** One phone. Each phone gets its own virtual gamepad, keyboard and mouse. */
class Player(val clientId: String, @Volatile var name: String, val slot: Int) {
    val links = CopyOnWriteArraySet<Link>()
    @Volatile var lastSeen = System.currentTimeMillis()
    var padId = 0; var padEpoch = -1
    var kbId = 0; var kbEpoch = -1
    var mouseId = 0; var mouseEpoch = -1
    @Volatile var lastKind = ""
}

object Hub {
    private const val TAG = "FireIME.Hub"
    private const val IDLE_DESTROY_MS = 120_000L

    lateinit var bridge: HidBridge
        private set
    private lateinit var prefs: SharedPreferences
    private lateinit var appCtx: Context
    private val nextDeviceId = AtomicInteger(1)
    val players = ConcurrentHashMap<String, Player>()
    private val devToPlayer = ConcurrentHashMap<Int, Player>()

    lateinit var serverId: String
        private set
    val shortId: String get() = serverId.replace("-", "").take(12)

    @Volatile var bleStatus = "—"
    @Volatile var tcpStatus = "—"

    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        appCtx = ctx.applicationContext
        prefs = ctx.getSharedPreferences("hub", Context.MODE_PRIVATE)
        serverId = prefs.getString("server_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("server_id", it).apply()
        }
        bridge = HidBridge(::onHidOutput, ::onHidAvailable)
        bridge.startWatching()
        Thread({ janitor() }, "hub-janitor").apply { isDaemon = true }.start()
    }

    val serverName: String
        get() = Settings.Global.getString(appCtx.contentResolver, "device_name")
            ?: Settings.Global.getString(appCtx.contentResolver, Settings.Global.DEVICE_NAME)
            ?: android.os.Build.MODEL

    val features: Int get() = (if (bridge.connected) Proto.F_HID else 0) or Proto.F_MIDI

    private fun slotFor(clientId: String): Int {
        val key = "slot_$clientId"
        val existing = prefs.getInt(key, 0)
        if (existing > 0) return existing
        val used = prefs.all.filterKeys { it.startsWith("slot_") }.values.mapNotNull { it as? Int }.toSet()
        var s = 1
        while (s in used) s++
        prefs.edit().putInt(key, s).apply()
        return s
    }

    fun onHello(link: Link, hello: Msg.Hello): Player {
        val p = players.getOrPut(hello.clientId) { Player(hello.clientId, hello.name, slotFor(hello.clientId)) }
        p.name = hello.name.ifBlank { "Telefono" }
        p.links.add(link)
        p.lastSeen = System.currentTimeMillis()
        Log.i(TAG, "hello ${p.name} slot ${p.slot} via ${link.transport} ${link.address}")
        link.send(Msg.Welcome(serverName, p.slot, features))
        return p
    }

    /** The helper (re)appeared: tell every phone, so they stop trying to start it. */
    private fun onHidAvailable() {
        Log.i(TAG, "HID helper available")
        for (p in players.values) for (l in p.links) l.send(Msg.Welcome(serverName, p.slot, features))
    }

    fun onLinkClosed(link: Link, p: Player?) {
        if (p == null) return
        p.links.remove(link)
        p.lastSeen = System.currentTimeMillis()
        if (p.links.isEmpty()) releaseAll(p)
    }

    fun onMessage(link: Link, p: Player, msg: Msg) {
        p.lastSeen = System.currentTimeMillis()
        when (msg) {
            is Msg.Gamepad -> { p.lastKind = "joypad"; bridge.input(ensurePad(p), padReport(msg)) }
            is Msg.Keyboard -> {
                p.lastKind = "tastiera"
                val r = ByteArray(9); r[0] = 1; r[1] = msg.modifiers.toByte()
                for (i in 0 until 6) r[3 + i] = (msg.keys.getOrNull(i) ?: 0).toByte()
                bridge.input(ensureKeyboard(p), r)
            }
            is Msg.Consumer -> {
                p.lastKind = "tastiera"
                bridge.input(ensureKeyboard(p), byteArrayOf(2, (msg.usage and 0xFF).toByte(), (msg.usage shr 8).toByte()))
            }
            is Msg.Mouse -> {
                p.lastKind = "mouse"
                bridge.input(ensureMouse(p), mouseReport(msg.buttons, msg.dx, msg.dy, msg.wheel, msg.pan))
            }
            is Msg.Midi -> { p.lastKind = "MIDI"; MidiService.send(msg.data) }
            is Msg.Ping -> link.send(Msg.Pong(msg.time))
            else -> {}
        }
    }

    private fun ensure(p: Player, kind: Int, getId: () -> Int, getEpoch: () -> Int, set: (Int, Int) -> Unit, label: String): Int {
        synchronized(p) {
            if (getId() != 0 && getEpoch() == bridge.epoch) return getId()
            val id = if (getId() != 0) getId() else nextDeviceId.getAndIncrement()
            bridge.create(id, kind, "FireIME P${p.slot} $label (${p.name})".take(120), "${p.clientId}-$kind")
            devToPlayer[id] = p
            set(id, bridge.epoch)
            return id
        }
    }

    private fun ensurePad(p: Player) = ensure(p, HidDescriptors.KIND_PAD, { p.padId }, { p.padEpoch },
        { id, e -> p.padId = id; p.padEpoch = e }, "Joypad")
    private fun ensureKeyboard(p: Player) = ensure(p, HidDescriptors.KIND_KEYBOARD, { p.kbId }, { p.kbEpoch },
        { id, e -> p.kbId = id; p.kbEpoch = e }, "Tastiera")
    private fun ensureMouse(p: Player) = ensure(p, HidDescriptors.KIND_MOUSE, { p.mouseId }, { p.mouseEpoch },
        { id, e -> p.mouseId = id; p.mouseEpoch = e }, "Mouse")

    private fun put16(r: ByteArray, off: Int, v: Int) {
        r[off] = (v and 0xFF).toByte(); r[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    fun padReport(g: Msg.Gamepad): ByteArray {
        val r = ByteArray(17)
        r[0] = 1
        put16(r, 1, g.lx + 32768); put16(r, 3, g.ly + 32768)
        put16(r, 5, g.rx + 32768); put16(r, 7, g.ry + 32768)
        put16(r, 9, g.lt.coerceIn(0, 1023)); put16(r, 11, g.rt.coerceIn(0, 1023))
        val up = g.buttons and Pad.UP != 0
        val down = g.buttons and Pad.DOWN != 0
        val left = g.buttons and Pad.LEFT != 0
        val right = g.buttons and Pad.RIGHT != 0
        r[13] = when {
            up && right -> 2; down && right -> 4; down && left -> 6; up && left -> 8
            up -> 1; right -> 3; down -> 5; left -> 7
            else -> 0
        }.toByte()
        var bits = 0
        fun map(flag: Int, button: Int) { if (g.buttons and flag != 0) bits = bits or (1 shl (button - 1)) }
        map(Pad.A, 1); map(Pad.B, 2); map(Pad.X, 4); map(Pad.Y, 5)
        map(Pad.L1, 7); map(Pad.R1, 8); map(Pad.START, 12); map(Pad.HOME, 13)
        map(Pad.L3, 14); map(Pad.R3, 15)
        put16(r, 14, bits)
        r[16] = if (g.buttons and Pad.SELECT != 0) 1 else 0
        return r
    }

    private fun mouseReport(buttons: Int, dx: Int, dy: Int, wheel: Int, pan: Int): ByteArray {
        val r = ByteArray(7)
        r[0] = (buttons and 0x1F).toByte()
        put16(r, 1, dx.coerceIn(-32767, 32767)); put16(r, 3, dy.coerceIn(-32767, 32767))
        r[5] = wheel.coerceIn(-127, 127).toByte(); r[6] = pan.coerceIn(-127, 127).toByte()
        return r
    }

    /** Neutral reports so nothing stays pressed when a phone disappears. */
    private fun releaseAll(p: Player) {
        synchronized(p) {
            if (p.padId != 0 && p.padEpoch == bridge.epoch) bridge.input(p.padId, padReport(Msg.Gamepad(0, 0, 0, 0, 0, 0, 0)))
            if (p.kbId != 0 && p.kbEpoch == bridge.epoch) {
                bridge.input(p.kbId, byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 0)); bridge.input(p.kbId, byteArrayOf(2, 0, 0))
            }
            if (p.mouseId != 0 && p.mouseEpoch == bridge.epoch) bridge.input(p.mouseId, mouseReport(0, 0, 0, 0, 0))
        }
    }

    private fun onHidOutput(id: Int, data: ByteArray) {
        val p = devToPlayer[id] ?: return
        if (id != p.padId || data.size < 6 || data[0].toInt() != 3) return
        val strong = data[4].toInt() and 0xFF
        val weak = data[5].toInt() and 0xFF
        val msg = Msg.Rumble(strong.coerceAtMost(100), weak.coerceAtMost(100))
        p.links.forEach { it.send(msg) }
    }

    private fun janitor() {
        while (true) {
            Thread.sleep(10_000)
            val now = System.currentTimeMillis()
            for (p in players.values) {
                if (p.links.isNotEmpty() || now - p.lastSeen < IDLE_DESTROY_MS) continue
                synchronized(p) {
                    for (id in listOf(p.padId, p.kbId, p.mouseId)) if (id != 0) { bridge.destroy(id); devToPlayer.remove(id) }
                    p.padId = 0; p.kbId = 0; p.mouseId = 0
                }
                players.remove(p.clientId)
            }
        }
    }
}
