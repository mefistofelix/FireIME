package com.fireime.client

import android.content.Context
import android.util.Log
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File

/**
 * Starts the FireIME UHID helper on a Fire TV through ADB over Wi-Fi.
 *
 * Fire OS refuses ADB connections from apps on the TV itself, so the phone does it.
 * The first time, the TV shows "Allow USB debugging?" for this phone's key: tick
 * "Always allow" once and every later start (e.g. after a TV reboot) is automatic.
 */
object AdbBootstrap {
    private const val TAG = "FireIME.Adb"

    fun launch(ctx: Context, host: String, port: Int = 5555): Result<String> = runCatching {
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        val keyPair = AdbKeyPair.read(priv, pub)
        val cmd = "APK=\$(pm path com.fireime.server | head -n1 | cut -d: -f2); " +
            "U=\$(pm list packages -U com.fireime.server | grep -o 'uid:[0-9]*' | head -n1 | cut -d: -f2); " +
            "[ -z \"\$APK\" ] && echo NO_SERVER && exit 1; " +
            "CLASSPATH=\$APK nohup app_process /system/bin com.fireime.server.helper.HelperMain \$U " +
            "> /data/local/tmp/fireime-helper.log 2>&1 & echo STARTED"
        Dadb.create(host, port, keyPair).use { adb ->
            val r = adb.shell(cmd)
            Log.i(TAG, "helper launch on $host: exit=${r.exitCode} ${r.allOutput}")
            if (!r.allOutput.contains("STARTED")) error(r.allOutput.ifBlank { "exit ${r.exitCode}" })
            r.allOutput.trim()
        }
    }
}
