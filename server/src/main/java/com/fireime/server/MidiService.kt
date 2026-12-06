package com.fireime.server

import android.media.midi.MidiDeviceService
import android.media.midi.MidiReceiver

/**
 * Virtual MIDI device "FireIME Wireless MIDI": notes played on the phones' pad grids
 * come out of its output port, visible to every MIDI app on the Fire TV.
 */
class MidiService : MidiDeviceService() {
    companion object {
        @Volatile private var instance: MidiService? = null

        fun send(data: ByteArray) {
            val receivers = instance?.outputPortReceivers ?: return
            if (receivers.isEmpty()) return
            try {
                receivers[0].send(data, 0, data.size, System.nanoTime())
            } catch (_: Exception) {
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onGetInputPortReceivers(): Array<MidiReceiver> = emptyArray()
}
