package com.fireime.server

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.util.Log
import com.fireime.server.helper.HelperMain
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/**
 * Connection from the app to the privileged UHID helper. If the helper is not running
 * it is started through the device's own ADB daemon (127.0.0.1:5555) – on first use
 * Fire OS asks once to allow debugging from this app's key.
 */
class HidBridge(private val ctx: Context, private val onOutput: (Int, ByteArray) -> Unit) {
    private val tag = "FireIME.Hid"
    @Volatile private var out: DataOutputStream? = null
    @Volatile var status: String = "non avviato"; private set
    /** Incremented on each (re)connection: devices created in older epochs are gone. */
    @Volatile var epoch = 0; private set
    val connected get() = out != null

    /** Blocking: connects, bootstrapping the helper if needed. Call from a background thread. */
    fun ensure(): Boolean {
        if (out != null) return true
        if (tryConnect()) return true
        status = "avvio helper via ADB locale…"
        try {
            launchHelper()
        } catch (e: Exception) {
            Log.w(tag, "launch failed", e)
            status = "ADB locale non disponibile: ${e.message}. Abilita Debug ADB nelle Opzioni sviluppatore " +
                "e accetta la richiesta di autorizzazione sulla TV."
            return false
        }
        repeat(30) {
            Thread.sleep(300)
            if (tryConnect()) return true
        }
        status = "helper avviato ma non raggiungibile"
        return false
    }

    private fun tryConnect(): Boolean {
        val s = LocalSocket()
        return try {
            s.connect(LocalSocketAddress(HelperMain.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            val o = DataOutputStream(BufferedOutputStream(s.outputStream))
            val i = DataInputStream(BufferedInputStream(s.inputStream))
            o.writeByte(HelperMain.CMD_HELLO); o.writeInt(HelperMain.VERSION); o.flush()
            s.soTimeout = 3000
            if (i.readUnsignedByte() != HelperMain.EVT_HELLO) throw IOException("bad hello")
            val v = i.readInt()
            s.soTimeout = 0
            if (v != HelperMain.VERSION) {
                Log.i(tag, "helper version $v != ${HelperMain.VERSION}, restarting it")
                o.writeByte(HelperMain.CMD_QUIT); o.flush()
                s.close()
                Thread.sleep(300)
                return false
            }
            epoch++
            out = o
            status = "attivo (helper v$v)"
            Thread({ readLoop(s, i) }, "hid-bridge").apply { isDaemon = true }.start()
            true
        } catch (e: IOException) {
            try { s.close() } catch (_: IOException) {}
            false
        }
    }

    private fun readLoop(s: LocalSocket, i: DataInputStream) {
        try {
            while (true) {
                when (i.readUnsignedByte()) {
                    HelperMain.EVT_OUTPUT -> {
                        val id = i.readInt()
                        val data = ByteArray(i.readUnsignedShort()); i.readFully(data)
                        onOutput(id, data)
                    }
                    HelperMain.EVT_HELLO -> i.readInt()
                    else -> throw IOException("bad event")
                }
            }
        } catch (_: IOException) {
        }
        out = null
        status = "helper disconnesso"
        try { s.close() } catch (_: IOException) {}
    }

    private fun launchHelper() {
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        val keyPair = AdbKeyPair.read(priv, pub)
        val apk = ctx.applicationInfo.sourceDir
        val cmd = "CLASSPATH=$apk nohup app_process /system/bin ${HelperMain::class.java.name} " +
            "${Process.myUid()} > /data/local/tmp/fireime-helper.log 2>&1 &"
        Dadb.create("127.0.0.1", 5555, keyPair).use { adb ->
            val r = adb.shell(cmd)
            Log.i(tag, "helper launch exit=${r.exitCode} ${r.allOutput}")
        }
    }

    private fun send(block: DataOutputStream.() -> Unit) {
        val o = out ?: return
        try {
            synchronized(o) { o.block(); o.flush() }
        } catch (e: IOException) {
            out = null
            status = "helper disconnesso"
        }
    }

    fun create(id: Int, kind: Int, name: String, uniq: String) = send {
        writeByte(HelperMain.CMD_CREATE); writeInt(id); writeByte(kind); writeUTF(name); writeUTF(uniq)
    }

    fun input(id: Int, report: ByteArray) = send {
        writeByte(HelperMain.CMD_INPUT); writeInt(id); writeShort(report.size); write(report)
    }

    fun destroy(id: Int) = send { writeByte(HelperMain.CMD_DESTROY); writeInt(id) }
}
