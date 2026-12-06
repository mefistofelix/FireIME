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
    val port: Int = Proto.TCP_PORT,
    val ble: BluetoothDevice? = null,
    val wifiSeen: Long = 0,
    val bleSeen: Long = 0,
    val hid: Boolean = true,
) {
    fun wifiOnline(now: Long = System.currentTimeMillis()) = ip != null && now - wifiSeen < 7000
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
 * Discovery (UDP broadcast + BLE scan) and the set of live connections. A phone can be
 * connected to several TVs at once; input goes to the [active] one.
 */
@SuppressLint("MissingPermission")
object Conn : LinkListener {
    private const val TAG = "FireIME.Conn"
    private lateinit var ctx: Context
    private val main = Handler(Looper.getMainLooper())

    val servers = MutableStateFlow<Map<String, ServerInfo>>(emptyMap())
    val connections = MutableStateFlow<Map<String, Connection>>(emptyMap())
    val active = MutableStateFlow<String?>(null)
    val bleScanning = MutableStateFlow(false)

    private val links = ConcurrentHashMap<String, ClientLink>()
    private val wanted = ConcurrentHashMap.newKeySet<String>()
    private val failures = ConcurrentHashMap<String, Int>()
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
    }

    // ---------------------------------------------------------------- connections

    fun connect(sid: String) {
        wanted.add(sid)
        active.value = sid
        Prefs.lastServer = sid
        failures[sid] = 0
        openLink(sid)
    }

    fun select(sid: String) {
        if (connections.value[sid] != null) { active.value = sid; Prefs.lastServer = sid }
    }

    fun disconnect(sid: String) {
        wanted.remove(sid)
        links.remove(sid)?.let { it.send(Msg.Bye); main.postDelayed({ it.close() }, 150) }
        connections.update { it - sid }
        if (active.value == sid) active.value = connections.value.keys.firstOrNull()
    }

    fun send(msg: Msg) {
        val sid = active.value ?: return
        links[sid]?.send(msg)
    }

    val activeConnection: Connection? get() = active.value?.let { connections.value[it] }

    fun serverName(sid: String?): String = sid?.let { servers.value[it]?.name } ?: "—"

    private fun openLink(sid: String) {
        if (links[sid]?.closed == false) return
        val s = servers.value[sid] ?: return
        val now = System.currentTimeMillis()
        val fails = failures[sid] ?: 0
        val canWifi = s.ip != null
        val canBle = s.ble != null && hasBlePermission()
        // Prefer Wi-Fi (lower latency); alternate with Bluetooth when attempts keep failing.
        val useWifi = when {
            canWifi && !canBle -> true
            !canWifi && canBle -> false
            !canWifi && !canBle -> return
            s.wifiOnline(now) && !s.bleOnline(now) -> true
            !s.wifiOnline(now) && s.bleOnline(now) -> false
            else -> fails % 2 == 0
        }
        val link = if (useWifi) TcpClientLink(sid, s.ip!!, s.port, this) else BleClientLink(sid, ctx, s.ble!!, this)
        links[sid] = link
        connections.update { it + (sid to Connection(sid, LinkState.CONNECTING, link.transport)) }
        link.start()
    }

    override fun onConnected(link: ClientLink) {
        failures[link.sid] = 0
        connections.update {
            val old = it[link.sid]
            it + (link.sid to Connection(link.sid, LinkState.CONNECTED, link.transport, old?.player ?: 0, old?.features ?: 0))
        }
    }

    override fun onMessage(link: ClientLink, msg: Msg) {
        when (msg) {
            is Msg.Welcome -> {
                connections.update { it + (link.sid to Connection(link.sid, LinkState.CONNECTED, link.transport, msg.player, msg.features)) }
                servers.update { m -> m[link.sid]?.let { m + (link.sid to it.copy(name = msg.serverName)) } ?: m }
                saveKnown()
                if (msg.features and Proto.F_HID == 0) maybeStartHelper(link.sid)
                else helperStatus.update { it - link.sid }
            }
            is Msg.Rumble -> if (active.value == link.sid) main.post { Haptics.rumble(msg.strong, msg.weak) }
            else -> {}
        }
    }

    override fun onClosed(link: ClientLink) {
        if (links[link.sid] !== link) return
        links.remove(link.sid)
        val sid = link.sid
        if (sid in wanted) {
            failures[sid] = (failures[sid] ?: 0) + 1
            connections.update { it + (sid to Connection(sid, LinkState.CONNECTING, link.transport)) }
            main.postDelayed({ if (sid in wanted) openLink(sid) }, 1500)
        } else {
            connections.update { it - sid }
        }
    }

    // ---------------------------------------------------------------- helper bootstrap

    /** Per-server message about starting the TV's virtual-input helper (absent = nothing to say). */
    val helperStatus = MutableStateFlow<Map<String, String>>(emptyMap())
    private val helperAttempt = ConcurrentHashMap<String, Long>()

    fun maybeStartHelper(sid: String, force: Boolean = false) {
        val ip = servers.value[sid]?.ip ?: run {
            helperStatus.update { it + (sid to "Input virtuale non attivo: collegati alla stessa rete Wi-Fi della TV per attivarlo.") }
            return
        }
        val now = System.currentTimeMillis()
        val last = helperAttempt[sid] ?: 0L
        if (!force && now - last < 20_000) return
        helperAttempt[sid] = now
        helperStatus.update {
            it + (sid to "Attivo l'input virtuale sulla TV… Se sulla TV compare \"Consentire il debug USB?\", " +
                "spunta \"Consenti sempre\" e premi OK.")
        }
        Thread({
            val r = AdbBootstrap.launch(ctx, ip)
            r.onFailure { e ->
                helperAttempt[sid] = System.currentTimeMillis()
                helperStatus.update {
                    it + (sid to "Impossibile attivare l'input virtuale (${e.message ?: e.javaClass.simpleName}). " +
                        "Sulla TV attiva Impostazioni → La mia Fire TV → Opzioni sviluppatore → Debug ADB, poi tocca qui per riprovare.")
                }
            }
            r.onSuccess {
                helperStatus.update { it + (sid to "Input virtuale avviato, in attesa della TV…") }
            }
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
                s.soTimeout = 400
                val buf = ByteArray(1024)
                val query = Proto.DISCOVERY_QUERY.toByteArray()
                var lastQuery = 0L
                while (discovering) {
                    val now = System.currentTimeMillis()
                    if (now - lastQuery > 1500) {
                        lastQuery = now
                        for (a in broadcastAddresses()) {
                            try { s.send(DatagramPacket(query, query.size, a, Proto.UDP_PORT)) } catch (_: Exception) {}
                        }
                        // Unicast to known servers too (works on networks that filter broadcast).
                        for (srv in servers.value.values) srv.ip?.let { ip ->
                            try { s.send(DatagramPacket(query, query.size, InetAddress.getByName(ip), Proto.UDP_PORT)) } catch (_: Exception) {}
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
                        upsert(sid) {
                            it.copy(name = j.optString("name", it.name), ip = ip, port = j.optInt("port", Proto.TCP_PORT),
                                wifiSeen = System.currentTimeMillis(), hid = j.optBoolean("hid", true))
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

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val sidBytes = record.getManufacturerSpecificData(Proto.BLE_MANUFACTURER_ID) ?: return
            val sid = sidBytes.joinToString("") { "%02x".format(it) }
            val name = record.deviceName ?: try { result.device.name } catch (_: SecurityException) { null }
            upsert(sid) { it.copy(name = if (it.wifiSeen > 0) it.name else (name ?: it.name), ble = result.device, bleSeen = System.currentTimeMillis()) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "BLE scan failed $errorCode")
            bleScanning.value = false
        }
    }

    fun startBleScan() {
        if (!discovering || bleScanning.value || !hasBlePermission()) return
        try {
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
            if (!adapter.isEnabled) return
            val scanner = adapter.bluetoothLeScanner ?: return
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.BLE_SERVICE))).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(listOf(filter), settings, scanCallback)
            bleScanning.value = true
        } catch (e: Exception) {
            Log.w(TAG, "BLE scan: $e")
        }
    }

    private fun stopBleScan() {
        if (!bleScanning.value) return
        try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
        bleScanning.value = false
    }

    // ---------------------------------------------------------------- persistence

    private fun loadKnown() {
        try {
            val arr = JSONArray(Prefs.knownServers)
            val map = mutableMapOf<String, ServerInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val sid = o.getString("sid")
                map[sid] = ServerInfo(sid, o.optString("name", "Fire TV"), o.optString("ip").ifEmpty { null }, o.optInt("port", Proto.TCP_PORT))
            }
            servers.value = map
        } catch (_: Exception) {}
    }

    private fun saveKnown() {
        val arr = JSONArray()
        for (s in servers.value.values) if (s.ip != null || s.sid in wanted) {
            arr.put(JSONObject().put("sid", s.sid).put("name", s.name).put("ip", s.ip ?: "").put("port", s.port))
        }
        Prefs.knownServers = arr.toString()
    }

    fun forget(sid: String) {
        disconnect(sid)
        servers.update { it - sid }
        saveKnown()
    }
}
