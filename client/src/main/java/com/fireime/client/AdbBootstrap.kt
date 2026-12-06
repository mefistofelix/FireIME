package com.fireime.client

import android.content.Context
import android.util.Log
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File

/**
 * Starts `fireimed` (the native input daemon shipped inside the FireIME Server APK) on a
 * Fire TV through ADB over Wi-Fi.
 *
 * Fire OS refuses ADB connections from apps on the TV itself, so the phone does it.
 * The first time the TV shows "Allow USB debugging?" for this phone's key: tick
 * "Always allow" once; every later start (e.g. after a TV reboot) is silent.
 */
object AdbBootstrap {
    private const val TAG = "FireIME.Adb"

    private const val CMD =
        "APK=\$(pm path com.fireime.server | head -n1 | cut -d: -f2); " +
            "[ -z \"\$APK\" ] && echo NO_SERVER && exit 1; " +
            "BIN=\$(ls \${APK%/*}/lib/*/libfireimed.so 2>/dev/null | head -n1); " +
            "[ -z \"\$BIN\" ] && echo NO_DAEMON && exit 1; " +
            // pidof matches the process name, not this shell's command line (pkill -f would kill us).
            "P=\$(pidof libfireimed.so); [ -n \"\$P\" ] && kill \$P; pkill -f 'fireime.server.helpe[r]'; sleep 0.3; " +
            "nohup \$BIN > /data/local/tmp/fireimed.log 2>&1 & sleep 0.3; echo STARTED"

    fun launch(ctx: Context, host: String, port: Int = 5555): Result<String> = runCatching {
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        val keyPair = AdbKeyPair.read(priv, pub)
        Dadb.create(host, port, keyPair).use { adb ->
            val r = adb.shell(CMD)
            Log.i(TAG, "daemon launch on $host: exit=${r.exitCode} ${r.allOutput}")
            if (!r.allOutput.contains("STARTED")) error(r.allOutput.trim().ifBlank { "exit ${r.exitCode}" })
            r.allOutput.trim()
        }
    }
}
