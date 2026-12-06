package com.fireime.server

import android.util.Log
import com.fireime.protocol.Msg
import com.fireime.protocol.Proto
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Wi-Fi transport: UDP discovery responder + TCP input server. */
class NetServer {
    private val tag = "FireIME.Net"
    @Volatile private var running = false
    private var tcp: ServerSocket? = null
    private var udp: DatagramSocket? = null

    fun start() {
        if (running) return
        running = true
        Thread({ tcpLoop() }, "tcp-accept").apply { isDaemon = true }.start()
        Thread({ udpLoop() }, "udp-discovery").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        try { tcp?.close() } catch (_: IOException) {}
        try { udp?.close() } catch (_: IOException) {}
    }

    private fun udpLoop() {
        while (running) {
            try {
                DatagramSocket(null).use { s ->
                    udp = s
                    s.reuseAddress = true
                    s.broadcast = true
                    s.bind(InetSocketAddress(Proto.UDP_PORT))
                    val buf = ByteArray(256)
                    while (running) {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val text = String(p.data, 0, p.length, Charsets.UTF_8)
                        if (!text.startsWith(Proto.DISCOVERY_QUERY)) continue
                        val json = JSONObject()
                            .put("id", Hub.serverId)
                            .put("sid", Hub.shortId)
                            .put("name", Hub.serverName)
                            .put("port", Proto.TCP_PORT)
                            .put("ver", Proto.VERSION)
                            .put("hid", Hub.bridge.connected)
                        val reply = (Proto.DISCOVERY_REPLY + json.toString()).toByteArray(Charsets.UTF_8)
                        s.send(DatagramPacket(reply, reply.size, p.socketAddress))
                    }
                }
            } catch (e: IOException) {
                if (running) { Log.w(tag, "udp: $e"); Thread.sleep(2000) }
            }
        }
    }

    private fun tcpLoop() {
        while (running) {
            try {
                ServerSocket().use { ss ->
                    tcp = ss
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress(Proto.TCP_PORT))
                    Hub.tcpStatus = "in ascolto su porta ${Proto.TCP_PORT}"
                    while (running) {
                        val s = ss.accept()
                        TcpLink(s).start()
                    }
                }
            } catch (e: IOException) {
                Hub.tcpStatus = "errore: ${e.message}"
                if (running) { Log.w(tag, "tcp: $e"); Thread.sleep(2000) }
            }
        }
    }

    private class TcpLink(private val socket: Socket) : Link {
        override val transport = "Wi-Fi"
        override val address: String = socket.inetAddress?.hostAddress ?: "?"
        private val queue = LinkedBlockingQueue<Msg>()
        @Volatile private var open = true

        fun start() {
            socket.tcpNoDelay = true
            socket.soTimeout = 8000
            Thread({ readLoop() }, "tcp-$address").apply { isDaemon = true }.start()
            Thread({ writeLoop() }, "tcp-w-$address").apply { isDaemon = true }.start()
        }

        override fun send(msg: Msg) { if (open) queue.offer(msg) }

        override fun close() {
            open = false
            try { socket.close() } catch (_: IOException) {}
        }

        private fun writeLoop() {
            try {
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                while (open) {
                    val m = queue.poll(1, TimeUnit.SECONDS) ?: continue
                    Msg.writeFramed(out, m)
                }
            } catch (_: Exception) {
            }
            close()
        }

        private fun readLoop() {
            var player: Player? = null
            try {
                val inp = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val buf = ByteArray(Proto.MAX_MESSAGE)
                while (open) {
                    val m = Msg.readFramed(inp, buf) ?: continue
                    val p = player
                    when {
                        m is Msg.Hello -> player = Hub.onHello(this, m)
                        m is Msg.Bye -> break
                        p != null -> Hub.onMessage(this, p, m)
                    }
                }
            } catch (_: Exception) {
            }
            close()
            Hub.onLinkClosed(this, player)
        }
    }
}
