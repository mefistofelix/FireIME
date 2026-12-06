package com.fireime.server

import android.media.midi.MidiDeviceService
import android.media.midi.MidiReceiver
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Virtual MIDI device "FireIME Wireless MIDI". Android starts it only when a MIDI app opens
 * the device; while alive it receives the phones' notes from the daemon (loopback UDP).
 */
class MidiService : MidiDeviceService() {
    @Volatile private var socket: DatagramSocket? = null

    override fun onCreate() {
        super.onCreate()
        Thread({
            try {
                DatagramSocket(null).use { s ->
                    socket = s
                    s.reuseAddress = true
                    s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 41238))
                    val buf = ByteArray(256)
                    while (true) {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val receivers = outputPortReceivers
                        if (receivers.isNotEmpty()) receivers[0].send(p.data, 0, p.length, System.nanoTime())
                    }
                }
            } catch (_: Exception) {
            }
        }, "midi-in").apply { isDaemon = true }.start()
    }

    override fun onDestroy() {
        try { socket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onGetInputPortReceivers(): Array<MidiReceiver> = emptyArray()
}
