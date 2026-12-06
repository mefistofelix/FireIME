package com.fireime.server.helper

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.system.exitProcess

/**
 * Privileged helper, started as the adb "shell" user through app_process (by a phone
 * running the FireIME client, over ADB on Wi-Fi):
 *
 *   CLASSPATH=<server apk> app_process /system/bin com.fireime.server.helper.HelperMain <appUid>
 *
 * It owns the /dev/uhid devices and is driven by the FireIME server app through a
 * loopback TCP socket (SELinux forbids apps from connecting to shell's unix sockets).
 * The connecting uid is checked through /proc/net/tcp: only the server app is accepted.
 */
object HelperMain {
    const val PORT = 41236
    const val VERSION = 4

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
            ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1")).apply { reuseAddress = true }
        } catch (e: IOException) {
            System.err.println("FireIME helper already running: $e")
            return
        }
        println("FireIME helper v$VERSION listening on 127.0.0.1:$PORT (allowed uid $allowedUid)")
        while (true) {
            val socket = try { server.accept() } catch (e: IOException) { continue }
            val uid = peerUid(socket.port)
            if (allowedUid >= 0 && uid != allowedUid && uid != 0 && uid != 2000) {
                System.err.println("rejected uid $uid")
                socket.close()
                continue
            }
            serve(socket)
        }
    }

    /** Finds the owner uid of the local TCP socket bound to [port] (the peer's end). */
    private fun peerUid(port: Int): Int {
        val hexPort = ":%04X".format(port)
        for (f in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                File(f).readLines().drop(1).forEach { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size > 7 && cols[1].endsWith(hexPort) && cols[3] == "01") return cols[7].toInt()
                }
            } catch (_: Exception) {
            }
        }
        return -1
    }

    private fun serve(socket: Socket) {
        socket.tcpNoDelay = true
        val devices = HashMap<Int, UhidDevice>()
        val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val inp = DataInputStream(BufferedInputStream(socket.getInputStream()))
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
                            println("created device $id kind $kind '$name'")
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
