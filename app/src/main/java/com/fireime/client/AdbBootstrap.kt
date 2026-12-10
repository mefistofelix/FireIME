package com.fireime.client

import android.content.Context
import android.util.Log
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Starts `fireimed` (the native input daemon shipped inside the FireIME APK) on a Fire TV
 * through ADB over Wi-Fi. ADB is used ONLY for that: once per TV boot, by whichever phone
 * finds the engine down. All input then goes phone → engine over plain UDP sockets; phones
 * never talk to ADB while the engine runs.
 *
 * Fire OS refuses ADB connections from apps on the TV itself, so a phone does it.
 * The first time the TV shows "Allow USB debugging?" for that phone: tick "Always allow" once.
 */
object AdbBootstrap {
    private const val TAG = "FireIME.Adb"
    private const val DISCOVERY_PORT = 41234

    private fun cmd(restart: Boolean) =
        "APK=\$(pm path com.fireime | head -n1 | cut -d: -f2); " +
            "[ -z \"\$APK\" ] && echo NO_SERVER && exit 1; " +
            "BIN=\$(ls \${APK%/*}/lib/*/libfireimed.so 2>/dev/null | head -n1); " +
            "[ -z \"\$BIN\" ] && echo NO_DAEMON && exit 1; " +
            // Wi-Fi switched off in the TV app: do not start the engine.
            "case \"\$(content query --uri content://com.fireime.state/flags 2>/dev/null)\" in *wifi=0*) echo WIFI_OFF; exit 1;; esac; " +
            // pidof matches the process name, not this shell's command line (pkill -f would kill us).
            "P=\$(pidof libfireimed.so); " +
            // Already running (started by another phone): leave it alone, its players stay connected.
            (if (restart) "[ -n \"\$P\" ] && kill \$P; sleep 0.3; " else "[ -n \"\$P\" ] && echo STARTED RUNNING && exit 0; ") +
            "nohup \$BIN > /data/local/tmp/fireimed.log 2>&1 & sleep 0.3; echo STARTED"

    /** True if the engine on [host] answers on its UDP discovery socket (no ADB involved). */
    fun engineAlive(host: String): Boolean = try {
        DatagramSocket().use { s ->
            s.soTimeout = 250
            val q = "FIREIME?".toByteArray()
            val addr = InetAddress.getByName(host)
            var ok = false
            for (i in 0 until 3) {
                s.send(DatagramPacket(q, q.size, addr, DISCOVERY_PORT))
                val buf = ByteArray(2048)
                val p = DatagramPacket(buf, buf.size)
                ok = try { s.receive(p); String(p.data, 0, p.length).startsWith("FIREIME!") } catch (_: Exception) { false }
                if (ok) break
            }
            ok
        }
    } catch (_: Exception) { false }

    /** [restart] = replace a running engine (only to upgrade it to a newer version). */
    fun launch(ctx: Context, host: String, restart: Boolean = false, port: Int = 5555): Result<String> = runCatching {
        if (!restart && engineAlive(host)) return@runCatching "RUNNING"
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        val keyPair = AdbKeyPair.read(priv, pub)
        Dadb.create(host, port, keyPair).use { adb ->
            val r = adb.shell(cmd(restart))
            Log.i(TAG, "daemon launch on $host: exit=${r.exitCode} ${r.allOutput}")
            if (!r.allOutput.contains("STARTED")) error(r.allOutput.trim().ifBlank { "exit ${r.exitCode}" })
            r.allOutput.trim()
        }
    }
}
