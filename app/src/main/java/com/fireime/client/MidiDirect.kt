package com.fireime.client

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue

/**
 * MIDI without the native engine: raw MIDI bytes by UDP to the TV app's virtual MIDI device
 * ("FireIME Wireless MIDI"), which is alive while a MIDI app on the TV has it open.
 */
object MidiDirect {
    const val PORT = 41238
    private val queue = LinkedBlockingQueue<Pair<String, ByteArray>>()

    private val thread = Thread({
        val s = DatagramSocket().apply { trafficClass = 0xB8 }
        val addrs = HashMap<String, InetAddress>()
        while (true) {
            val (ip, data) = queue.take()
            try {
                val a = addrs.getOrPut(ip) { InetAddress.getByName(ip) }
                s.send(DatagramPacket(data, data.size, a, PORT))
            } catch (_: Exception) {}
        }
    }, "midi-tx").apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }

    fun send(ip: String, data: ByteArray) { queue.offer(ip to data) }
}
