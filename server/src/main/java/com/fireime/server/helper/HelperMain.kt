package com.fireime.server.helper

import android.net.LocalServerSocket
import android.net.LocalSocket
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlin.system.exitProcess

/**
 * Privileged helper, started as the adb "shell" user through app_process:
 *
 *   CLASSPATH=<server apk> app_process /system/bin com.fireime.server.helper.HelperMain <appUid>
 *
 * It owns the /dev/uhid devices and is driven by the FireIME server app through an
 * abstract local socket. Only the server app's uid (and root/shell for debugging)
 * may connect.
 */
object HelperMain {
    const val SOCKET_NAME = "fireime_uhid"
    const val VERSION = 3

    const val CMD_CREATE = 1
    const val CMD_INPUT = 2
    const val CMD_DESTROY = 3
    const val CMD_HELLO = 4
    const val CMD_QUIT = 5

    const val EVT_OUTPUT = 1
    const val EVT_HELLO = 4

    @JvmStatic
    fun main(args: Array<String>) {
        val allowedUid = args.getOrNull(0)?.toIntOrNull() ?: -1
        val server = try {
            LocalServerSocket(SOCKET_NAME)
        } catch (e: IOException) {
            System.err.println("FireIME helper already running: $e")
            return
        }
        println("FireIME helper v$VERSION listening (allowed uid $allowedUid)")
        while (true) {
            val socket = try { server.accept() } catch (e: IOException) { continue }
            val uid = try { socket.peerCredentials.uid } catch (e: IOException) { -1 }
            if (uid != allowedUid && uid != 0 && uid != 2000) {
                System.err.println("rejected uid $uid")
                socket.close()
                continue
            }
            serve(socket)
        }
    }

    private fun serve(socket: LocalSocket) {
        val devices = HashMap<Int, UhidDevice>()
        val out = DataOutputStream(BufferedOutputStream(socket.outputStream))
        val inp = DataInputStream(BufferedInputStream(socket.inputStream))
        val onOutput: (Int, ByteArray) -> Unit = { id, data ->
            try {
                synchronized(out) {
                    out.writeByte(EVT_OUTPUT); out.writeInt(id); out.writeShort(data.size); out.write(data); out.flush()
                }
            } catch (_: IOException) {
            }
        }
        try {
            while (true) {
                when (inp.readUnsignedByte()) {
                    CMD_HELLO -> {
                        inp.readInt()
                        synchronized(out) { out.writeByte(EVT_HELLO); out.writeInt(VERSION); out.flush() }
                    }
                    CMD_CREATE -> {
                        val id = inp.readInt()
                        val kind = inp.readUnsignedByte()
                        val name = inp.readUTF()
                        val uniq = inp.readUTF()
                        devices.remove(id)?.destroy()
                        try {
                            devices[id] = UhidDevice(id, kind, name, uniq, onOutput)
                        } catch (e: Exception) {
                            System.err.println("create $id failed: $e")
                        }
                    }
                    CMD_INPUT -> {
                        val id = inp.readInt()
                        val len = inp.readUnsignedShort()
                        val data = ByteArray(len); inp.readFully(data)
                        try { devices[id]?.input(data) } catch (e: Exception) { System.err.println("input $id: $e") }
                    }
                    CMD_DESTROY -> devices.remove(inp.readInt())?.destroy()
                    CMD_QUIT -> {
                        devices.values.forEach { it.destroy() }
                        exitProcess(0)
                    }
                    else -> throw IOException("bad command")
                }
            }
        } catch (_: IOException) {
        } finally {
            devices.values.forEach { it.destroy() }
            try { socket.close() } catch (_: IOException) {}
        }
    }
}
