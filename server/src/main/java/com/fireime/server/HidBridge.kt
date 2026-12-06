package com.fireime.server

import android.util.Log
import com.fireime.server.helper.HelperMain
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Connection from the app to the privileged UHID helper (loopback TCP).
 *
 * Fire OS refuses ADB connections coming from the TV itself, so the helper is started
 * by a phone running the FireIME client (ADB over Wi-Fi). This class just keeps trying
 * to reach it and reports when it becomes available.
 */
class HidBridge(
    private val onOutput: (Int, ByteArray) -> Unit,
    private val onAvailable: () -> Unit,
) {
    private val tag = "FireIME.Hid"
    @Volatile private var out: DataOutputStream? = null
    @Volatile var status: String = "in attesa: lo attiva il primo telefono che si collega"; private set
    /** Incremented on each (re)connection: devices created in older epochs are gone. */
    @Volatile var epoch = 0; private set
    val connected get() = out != null

    fun startWatching() {
        Thread({
            while (true) {
                if (out == null && tryConnect()) onAvailable()
                Thread.sleep(if (out == null) 1500 else 5000)
            }
        }, "hid-watch").apply { isDaemon = true }.start()
    }

    @Synchronized
    private fun tryConnect(): Boolean {
        if (out != null) return true
        val s = Socket()
        return try {
            s.connect(InetSocketAddress("127.0.0.1", HelperMain.PORT), 1000)
            s.tcpNoDelay = true
            val o = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            val i = DataInputStream(BufferedInputStream(s.getInputStream()))
            o.writeByte(HelperMain.CMD_HELLO); o.writeInt(HelperMain.VERSION); o.flush()
            s.soTimeout = 3000
            if (i.readUnsignedByte() != HelperMain.EVT_HELLO) throw IOException("bad hello")
            val v = i.readInt()
            s.soTimeout = 0
            if (v != HelperMain.VERSION) {
                Log.i(tag, "helper version $v != ${HelperMain.VERSION}, asking it to quit")
                o.writeByte(HelperMain.CMD_QUIT); o.flush()
                s.close()
                status = "helper obsoleto: verrà riavviato dal prossimo telefono"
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

    private fun readLoop(s: Socket, i: DataInputStream) {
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
        status = "helper terminato: verrà riavviato dal prossimo telefono"
        try { s.close() } catch (_: IOException) {}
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
