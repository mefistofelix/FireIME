package com.fireime.client

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.fireime.protocol.Msg
import com.fireime.protocol.Proto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ServerInfo(
    val sid: String,
    val name: String,
    val ip: String? = null,
    val port: Int = Proto.INPUT_PORT,
    val ble: BluetoothDevice? = null,
    /** Paired TV usable as Bluetooth HID host (no app/ADB needed on the TV). */
    val bt: BluetoothDevice? = null,
    /** Last reply from the native daemon (input engine running). */
    val daemonSeen: Long = 0,
    val daemonVersion: Int = 0,
    /** Last reply from the TV app (TV reachable, engine not running). */
    val appSeen: Long = 0,
    val bleSeen: Long = 0,
) {
    fun daemonOnline(now: Long = System.currentTimeMillis()) = now - daemonSeen < 5000
    fun wifiOnline(now: Long = System.currentTimeMillis()) = ip != null && (daemonOnline(now) || now - appSeen < 5000)
    fun bleOnline(now: Long = System.currentTimeMillis()) = ble != null && now - bleSeen < 12000
}

enum class LinkState { CONNECTING, CONNECTED }

data class Connection(
    val sid: String,
    val state: LinkState,
    val transport: String,
    val player: Int = 0,
    val features: Int = 0,
)

/**
 * Discovery (UDP broadcast + BLE scan), session management and the input path.
 * A phone can be connected to several TVs at once; input goes to the [active] one.
 */
@SuppressLint("MissingPermission")
object Conn : LinkListener {
    private const val TAG = "FireIME.Conn"
    private lateinit var ctx: Context
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("conn-tick").apply { start() }
    private val tickHandler = Handler(worker.looper)

    val servers = MutableStateFlow<Map<String, ServerInfo>>(emptyMap())
    val connections = MutableStateFlow<Map<String, Connection>>(emptyMap())
    val active = MutableStateFlow<String?>(null)
    /** Round-trip time to the active TV in milliseconds (-1 = unknown). */
    val rttMs = MutableStateFlow(-1)
    /** Per-server message about starting the TV's input engine. */
    val helperStatus = MutableStateFlow<Map<String, String>>(emptyMap())

    private val links = ConcurrentHashMap<String, ClientLink>()
    private val wanted = ConcurrentHashMap.newKeySet<String>()
    private val helperAttempt = ConcurrentHashMap<String, Long>()
    private val helperRunning = ConcurrentHashMap.newKeySet<String>()
    private var autoConnectDone = false
    private var startedActivities = 0
    @Volatile private var discovering = false

    fun init(app: Application) {
        ctx = app
        loadKnown()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) { if (startedActivities++ == 0) startDiscovery() }
            override fun onActivityStopped(a: Activity) { if (--startedActivities == 0) stopDiscovery() }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        BtHid.init(app)
        BtHid.onChange = { main.post { onBtChange() } }
        // Just paired (from the FireIME TV app): connect to that TV as controller right away.
        BtHid.onBonded = { d -> main.post { onBtChange(); connect(btSid(d)) } }
        startBt()
        tickHandler.post(ticker)
    }

    /** Registers the phone as Bluetooth controller and lists the paired TVs. */
    fun startBt() {
        BtHid.start()
        main.post { onBtChange() }
    }

    /** Same FNV-1a 48-bit id as the TV side (from the TV name), so Wi-Fi and Bluetooth entries merge. */
    fun sidOf(name: String): String {
        var h = 1469598103934665603uL
        for (b in name.toByteArray(Charsets.UTF_8)) { h = h xor (b.toULong() and 0xFFu); h *= 1099511628211uL }
        return "%012x".format((h and 0xFFFFFFFFFFFFuL).toLong())
    }

    private fun btSid(d: BluetoothDevice): String =
        servers.value.values.firstOrNull { it.bt?.address == d.address }?.sid
            ?: sidOf(try { d.name } catch (_: SecurityException) { null } ?: d.address)

    private fun onBtChange() {
        for (d in BtHid.bondedTvs()) {
            val sid = btSid(d)
            val name = try { d.name } catch (_: SecurityException) { null } ?: "Fire TV"
            upsert(sid) { it.copy(name = if (it.ip != null) it.name else name, bt = d) }
        }
        val host = BtHid.host.value
        if (host != null) {
            val sid = btSid(host)
            if (servers.value[sid]?.bt == null) {
                val name = try { host.name } catch (_: SecurityException) { null } ?: "Fire TV"
                upsert(sid) { it.copy(name = if (it.ip != null) it.name else name, bt = host) }
            }
            // The TV connected to us (e.g. just paired from its settings): make it the active one.
            wanted.add(sid)
            if (active.value == null || connections.value[active.value]?.state != LinkState.CONNECTED) {
                active.value = sid; Prefs.lastServer = sid
            }
        }
        for (sid in servers.value.keys) recompute(sid)
    }

    private val players = ConcurrentHashMap<String, Pair<Int, Int>>()

    private fun btConnected(sid: String): Boolean {
        val h = BtHid.host.value ?: return false
        return servers.value[sid]?.bt?.address == h.address
    }

    private fun recompute(sid: String) {
        val l = links[sid]?.takeIf { Prefs.adbEngine }
        val wifiUp = l?.connected == true
        val btUp = Prefs.useBt && btConnected(sid)
        val c = when {
            // Label = the path input actually takes (see send()).
            btUp && (Prefs.preferBt || !wifiUp) -> Connection(sid, LinkState.CONNECTED, "Bluetooth")
            wifiUp -> players[sid].let { Connection(sid, LinkState.CONNECTED, l!!.transport, it?.first ?: 0, it?.second ?: 0) }
            sid in wanted -> Connection(sid, LinkState.CONNECTING,
                if (servers.value[sid]?.bt != null && Prefs.useBt && (Prefs.preferBt || !Prefs.adbEngine)) "Bluetooth" else l?.transport ?: "Wi-Fi")
            else -> null
        }
        connections.update { if (c == null) it - sid else it + (sid to c) }
    }

    /** Wi-Fi switch on the phone: off closes the links to the engine (MIDI still goes over Wi-Fi). */
    fun setWifi(on: Boolean) {
        Prefs.adbEngine = on
        if (!on) {
            for (sid in links.keys.toList()) links.remove(sid)?.close()
            helperStatus.value = emptyMap()
        } else for (sid in wanted) {
            openLink(sid)
            val s = servers.value[sid]
            if (s != null && !s.daemonOnline() && s.ip != null) maybeStartHelper(sid, force = true)
        }
        for (sid in servers.value.keys) recompute(sid)
    }

    /** Bluetooth switch on the phone: off leaves the TV as controller. */
    fun setBt(on: Boolean) {
        Prefs.useBt = on
        if (on) {
            BtHid.start()
            active.value?.let { sid -> servers.value[sid]?.bt?.let { BtHid.connect(it) } }
        } else BtHid.stop()
        for (sid in servers.value.keys) recompute(sid)
    }

    fun setPreferBt(on: Boolean) {
        Prefs.preferBt = on
        for (sid in servers.value.keys) recompute(sid)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            for (l in links.values) { l.tick(now); l.ping(now) }
            // Engine down (e.g. TV rebooted) and we know where the TV is: start it again.
            if (Prefs.adbEngine) for (sid in wanted) {
                val l = links[sid] ?: continue
                val s = servers.value[sid] ?: continue
                if (!l.connected && l is UdpClientLink && !s.daemonOnline(now)) maybeStartHelper(sid)
                if (l.connected && s.daemonOnline(now) && s.daemonVersion in 1 until Proto.DAEMON_VERSION) maybeStartHelper(sid, upgrade = true)
            }
            tickHandler.postDelayed(this, 250)
        }
    }

    // ---------------------------------------------------------------- input path

    private var lastGamepad: Msg.Gamepad? = null

    fun send(msg: Msg) {
        val sid = active.value
        val l = sid?.let { links[it] }?.takeIf { it.connected && Prefs.adbEngine }
        // Bluetooth when it is the only path, or when preferred and connected; MIDI always over Wi-Fi.
        val bt = msg !is Msg.Midi && Prefs.useBt && BtHid.host.value != null && (l == null || Prefs.preferBt)
        if (l == null || bt) {
            if (msg is Msg.Midi) {
                val ip = sid?.let { servers.value[it]?.ip } ?: return
                MidiDirect.send(ip, msg.data)
                if (msg.data.isNotEmpty() && (msg.data[0].toInt() and 0xF0) == 0x80) MidiDirect.send(ip, msg.data)
            } else if (Prefs.useBt) BtHid.send(msg)
            return
        }
        l.send(msg)
        // Releases are critical (a lost one = stuck key): send them twice, they are idempotent.
        val release = when (msg) {
            is Msg.Gamepad -> (msg.buttons == 0 && msg.lt == 0 && msg.rt == 0 && (lastGamepad?.let { it.buttons != 0 || it.lt != 0 || it.rt != 0 } ?: false))
                .also { lastGamepad = msg }
            is Msg.Keyboard -> msg.keys.all { it == 0 }
            is Msg.Consumer -> msg.usage == 0
            is Msg.Mouse -> msg.dx == 0 && msg.dy == 0 && msg.wheel == 0 && msg.pan == 0
            is Msg.Midi -> msg.data.isNotEmpty() && (msg.data[0].toInt() and 0xF0) == 0x80
            else -> false
        }
        if (release) l.send(msg)
    }

    // ---------------------------------------------------------------- sessions

    fun connect(sid: String) {
        wanted.add(sid)
        active.value = sid
        Prefs.lastServer = sid
        openLink(sid)
        val s = servers.value[sid]
        s?.bt?.let { BtHid.connect(it) }
        if (Prefs.adbEngine && s != null && !s.daemonOnline() && s.ip != null) maybeStartHelper(sid, force = true)
        recompute(sid)
    }

    fun select(sid: String) {
        if (connections.value[sid] != null) {
            active.value = sid; Prefs.lastServer = sid; rttMs.value = -1
            servers.value[sid]?.bt?.let { BtHid.connect(it) }
        }
    }

    fun disconnect(sid: String) {
        wanted.remove(sid)
        links.remove(sid)?.close()
        if (btConnected(sid)) BtHid.disconnect()
        connections.update { it - sid }
        if (active.value == sid) active.value = connections.value.keys.firstOrNull()
    }

    fun serverName(sid: String?): String = sid?.let { servers.value[it]?.name } ?: "—"

    private fun openLink(sid: String) {
        if (!Prefs.adbEngine) return
        if (links[sid]?.closed == false) return
        val s = servers.value[sid] ?: return
        val link = when {
            s.ip != null && (s.wifiOnline() || !s.bleOnline() || !hasBlePermission()) -> UdpClientLink(sid, s.ip, s.port, this)
            s.ble != null && hasBlePermission() -> BleClientLink(sid, ctx, s.ble, this)
            else -> return
        }
        links[sid] = link
        link.start()
    }

    override fun onConnected(link: ClientLink) {
        helperStatus.update { it - link.sid }
        main.post { recompute(link.sid) }
    }

    override fun onLost(link: ClientLink) {
        if (links[link.sid] !== link) return
        main.post { recompute(link.sid) }
        // Wi-Fi gone but BLE visible (or vice versa): switch transport.
        val s = servers.value[link.sid] ?: return
        val better = (link is UdpClientLink && !s.wifiOnline() && s.bleOnline()) || (link is BleClientLink && s.wifiOnline())
        if (better) main.post { links.remove(link.sid)?.close(); if (link.sid in wanted) openLink(link.sid) }
    }

    override fun onMessage(link: ClientLink, msg: Msg) {
        when (msg) {
            is Msg.Welcome -> {
                players[link.sid] = msg.player to msg.features
                main.post { recompute(link.sid) }
                if (msg.serverName.isNotEmpty()) servers.update { m -> m[link.sid]?.let { m + (link.sid to it.copy(name = msg.serverName)) } ?: m }
                saveKnown()
            }
            is Msg.Pong -> if (active.value == link.sid) rttMs.value = ((System.nanoTime() - msg.time) / 1_000_000).toInt()
            is Msg.Rumble -> if (active.value == link.sid) main.post { Haptics.rumble(msg.strong, msg.weak) }
            else -> {}
        }
    }

    // ---------------------------------------------------------------- engine bootstrap

    fun maybeStartHelper(sid: String, force: Boolean = false, upgrade: Boolean = false) {
        val ip = servers.value[sid]?.ip ?: return
        val now = System.currentTimeMillis()
        if (!force && now - (helperAttempt[sid] ?: 0L) < 15_000) return
        if (now - (helperAttempt[sid] ?: 0L) < 2_000) return
        if (!helperRunning.add(sid)) return // an attempt (maybe waiting for the TV prompt) is in flight
        helperAttempt[sid] = now
        helperStatus.update {
            it + (sid to "Avvio il motore di input sulla TV… Se la TV chiede \"Consentire il debug USB?\", " +
                "spunta \"Consenti sempre\" e premi OK.")
        }
        Thread({
            AdbBootstrap.launch(ctx, ip, restart = upgrade)
                .onSuccess {
                    helperAttempt[sid] = System.currentTimeMillis()
                    if (links[sid]?.connected != true) helperStatus.update { it + (sid to "Motore avviato, collegamento…") }
                }
                .onFailure { e ->
                    helperAttempt[sid] = System.currentTimeMillis()
                    val why = e.message ?: e.javaClass.simpleName
                    val hint = if (why.contains("NO_SERVER")) "Sulla TV manca l'app FireIME."
                    else if (why.contains("WIFI_OFF")) "Il Wi-Fi è disattivato nell'app FireIME sulla TV."
                    else "Attiva sulla TV: Impostazioni → La mia Fire TV → Opzioni sviluppatore → Debug ADB."
                    helperStatus.update { it + (sid to "Impossibile avviare il motore ($why). $hint Tocca per riprovare.") }
                }
            helperRunning.remove(sid)
        }, "adb-bootstrap").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- discovery

    private fun upsert(sid: String, f: (ServerInfo) -> ServerInfo) {
        servers.update { m -> m + (sid to f(m[sid] ?: ServerInfo(sid, "Fire TV"))) }
        if (!autoConnectDone && sid == Prefs.lastServer && sid !in wanted) {
            autoConnectDone = true
            main.post { connect(sid) }
        }
    }

    fun startDiscovery() {
        if (discovering) return
        discovering = true
        Thread({ udpLoop() }, "udp-discovery").apply { isDaemon = true }.start()
        startBleScan()
        // Known TV whose engine is down (e.g. after a reboot): reconnect immediately.
        Prefs.lastServer?.let { sid -> if (!autoConnectDone && servers.value[sid]?.ip != null) { autoConnectDone = true; main.post { connect(sid) } } }
    }

    fun stopDiscovery() {
        discovering = false
        stopBleScan()
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val list = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { list.add(it) }
            }
        } catch (_: Exception) {}
        return list.distinct()
    }

    private fun udpLoop() {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("fireime").apply { setReferenceCounted(false) }
        try {
            lock.acquire()
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 300
                val buf = ByteArray(2048)
                val query = Proto.DISCOVERY_QUERY.toByteArray()
                var lastQuery = 0L
                while (discovering) {
                    val now = System.currentTimeMillis()
                    if (now - lastQuery > 1500) {
                        lastQuery = now
                        val targets = broadcastAddresses() + servers.value.values.mapNotNull { it.ip?.let { ip -> InetAddress.getByName(ip) } }
                        for (a in targets) for (port in intArrayOf(Proto.UDP_PORT, Proto.APP_DISCOVERY_PORT)) {
                            try { s.send(DatagramPacket(query, query.size, a, port)) } catch (_: Exception) {}
                        }
                    }
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val text = String(p.data, 0, p.length, Charsets.UTF_8)
                        if (!text.startsWith(Proto.DISCOVERY_REPLY)) continue
                        val j = JSONObject(text.removePrefix(Proto.DISCOVERY_REPLY))
                        val sid = j.getString("sid")
                        val ip = p.address.hostAddress
                        val isDaemon = j.optBoolean("hid", false)
                        val t = System.currentTimeMillis()
                        upsert(sid) {
                            it.copy(
                                name = j.optString("name", it.name), ip = ip, port = j.optInt("port", Proto.INPUT_PORT),
                                daemonSeen = if (isDaemon) t else it.daemonSeen,
                                daemonVersion = if (isDaemon) j.optInt("dv", 0) else it.daemonVersion,
                                appSeen = if (!isDaemon) t else it.appSeen,
                            )
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "udp discovery: $e")
        } finally {
            try { lock.release() } catch (_: Exception) {}
        }
    }

    fun hasBlePermission(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return perms.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private var bleScanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val sidBytes = record.getManufacturerSpecificData(Proto.BLE_MANUFACTURER_ID) ?: return
            val sid = sidBytes.joinToString("") { "%02x".format(it) }
            val name = record.deviceName ?: try { result.device.name } catch (_: SecurityException) { null }
            upsert(sid) { it.copy(name = if (it.ip != null) it.name else (name ?: it.name), ble = result.device, bleSeen = System.currentTimeMillis()) }
        }

        override fun onScanFailed(errorCode: Int) { bleScanning = false }
    }

    fun startBleScan() {
        if (!discovering || bleScanning || !hasBlePermission()) return
        try {
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
            if (!adapter.isEnabled) return
            val scanner = adapter.bluetoothLeScanner ?: return
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.BLE_SERVICE))).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
            scanner.startScan(listOf(filter), settings, scanCallback)
            bleScanning = true
        } catch (e: Exception) {
            Log.w(TAG, "BLE scan: $e")
        }
    }

    private fun stopBleScan() {
        if (!bleScanning) return
        try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
        bleScanning = false
    }

    // ---------------------------------------------------------------- persistence

    private fun loadKnown() {
        try {
            val arr = JSONArray(Prefs.knownServers)
            val map = mutableMapOf<String, ServerInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val sid = o.getString("sid")
                map[sid] = ServerInfo(sid, o.optString("name", "Fire TV"), o.optString("ip").ifEmpty { null }, o.optInt("port", Proto.INPUT_PORT))
            }
            servers.value = map
        } catch (_: Exception) {}
    }

    private fun saveKnown() {
        val arr = JSONArray()
        for (s in servers.value.values) if (s.ip != null) {
            arr.put(JSONObject().put("sid", s.sid).put("name", s.name).put("ip", s.ip).put("port", s.port))
        }
        Prefs.knownServers = arr.toString()
    }
}
