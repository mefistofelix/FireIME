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
    private lateinit var responder: Daemon.Responder

    override fun onCreate() {
        super.onCreate()
        // While a MIDI app has us open, phones must be able to find this TV and send notes
        // directly (no native engine / ADB needed for MIDI).
        responder = Daemon.Responder(this).also { it.start() }
        Thread({
            try {
                DatagramSocket(null).use { s ->
                    socket = s
                    s.reuseAddress = true
                    s.bind(InetSocketAddress(41238)) // loopback from the daemon + phones on the LAN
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
        responder.stop()
        super.onDestroy()
    }

    override fun onGetInputPortReceivers(): Array<MidiReceiver> = emptyArray()
}
