package com.fireime.server

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * The real work is done by the native daemon `fireimed` (started from the phone over ADB).
 * The app only needs to ask it for status and, while the daemon is not running, answer
 * discovery so phones can find the TV and start it.
 */
object Daemon {
    const val DISCOVERY_PORT = 41234
    const val APP_DISCOVERY_PORT = 41233
    const val INPUT_PORT = 41235

    @Volatile var lastStatus: JSONObject? = null
        private set

    fun deviceName(ctx: Context): String =
        Settings.Global.getString(ctx.contentResolver, "device_name")
            ?: Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME)
            ?: android.os.Build.MODEL

    /** Same FNV-1a 48-bit hash the daemon uses, so phones see one TV whoever answers. */
    fun sid(name: String): String {
        var h = 1469598103934665603uL
        for (b in name.toByteArray(Charsets.UTF_8)) { h = h xor (b.toULong() and 0xFFu); h *= 1099511628211uL }
        return "%012x".format((h and 0xFFFFFFFFFFFFuL).toLong())
    }

    /** Asks the local daemon for its status (blocking, ~ms). Null if it is not running. */
    fun query(): JSONObject? {
        val r = try {
            DatagramSocket().use { s ->
                s.soTimeout = 300
                val q = "FIREIME?".toByteArray()
                s.send(DatagramPacket(q, q.size, InetAddress.getByName("127.0.0.1"), DISCOVERY_PORT))
                val buf = ByteArray(2048)
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val text = String(p.data, 0, p.length, Charsets.UTF_8)
                if (text.startsWith("FIREIME!")) JSONObject(text.removePrefix("FIREIME!")) else null
            }
        } catch (e: SocketTimeoutException) { null } catch (e: Exception) { null }
        lastStatus = r
        return r
    }

    /**
     * Discovery responder used only while the app is visible or the Bluetooth service runs:
     * tells phones "this TV exists, start the daemon via ADB".
     */
    class Responder(private val ctx: Context) {
        @Volatile private var running = false
        private var socket: DatagramSocket? = null

        fun start() {
            if (running) return
            running = true
            Thread({
                try {
                    DatagramSocket(null).use { s ->
                        socket = s
                        s.reuseAddress = true
                        s.bind(InetSocketAddress(APP_DISCOVERY_PORT))
                        val buf = ByteArray(64)
                        while (running) {
                            val p = DatagramPacket(buf, buf.size)
                            s.receive(p)
                            if (!String(p.data, 0, p.length).startsWith("FIREIME?")) continue
                            val name = deviceName(ctx)
                            val j = JSONObject().put("sid", sid(name)).put("name", name)
                                .put("port", INPUT_PORT).put("ver", 2).put("hid", false).put("app", true)
                            val reply = ("FIREIME!$j").toByteArray()
                            s.send(DatagramPacket(reply, reply.size, p.socketAddress))
                        }
                    }
                } catch (_: Exception) {
                }
            }, "app-discovery").apply { isDaemon = true }.start()
        }

        fun stop() {
            running = false
            try { socket?.close() } catch (_: Exception) {}
        }
    }
}
