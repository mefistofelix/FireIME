package com.fireime.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Only restarts the optional Bluetooth bridge; Wi-Fi needs nothing running on the TV. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BleService.enabled(context)) BleService.setEnabled(context, true)
    }
}
