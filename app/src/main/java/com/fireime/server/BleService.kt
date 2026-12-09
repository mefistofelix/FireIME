package com.fireime.server

import com.fireime.client.R
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Optional foreground service for phones without Wi-Fi: advertises the BLE service and
 * bridges it to the daemon. Off by default to keep the TV free of background processes.
 */
class BleService : Service() {
    companion object {
        @Volatile var ble: BleServer? = null
            private set

        fun enabled(ctx: Context) = ctx.getSharedPreferences("tv", Context.MODE_PRIVATE).getBoolean("ble", false)

        fun setEnabled(ctx: Context, on: Boolean) {
            ctx.getSharedPreferences("tv", Context.MODE_PRIVATE).edit().putBoolean("ble", on).apply()
            // The boot receiver exists only for Bluetooth: keep it disabled otherwise, so the app
            // never wakes up on its own.
            ctx.packageManager.setComponentEnabledSetting(
                android.content.ComponentName(ctx, BootReceiver::class.java),
                if (on) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
            val i = Intent(ctx, BleService::class.java)
            if (on) ctx.startForegroundService(i) else ctx.stopService(i)
        }
    }

    private lateinit var responder: Daemon.Responder

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ble", "FireIME Bluetooth", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "ble")
            .setContentTitle("FireIME Bluetooth attivo")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(1, n)
        responder = Daemon.Responder(this).also { it.start() }
        ble = BleServer(this).also { it.start(Daemon.sid(Daemon.deviceName(this))) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        ble?.stop()
        ble = null
        responder.stop()
        super.onDestroy()
    }
}
