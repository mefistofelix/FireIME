package com.fireime.server

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * What the TV accepts from phones: Wi-Fi (native engine) and/or Bluetooth (phone as HID controller).
 * Both on by default.
 */
object ServerState {
    private const val TAG = "FireIME.State"
    private const val HID_HOST = 4 // BluetoothProfile.HID_HOST (hidden constant)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("server", Context.MODE_PRIVATE)

    fun wifi(ctx: Context) = prefs(ctx).getBoolean("wifi", true)
    fun bt(ctx: Context) = prefs(ctx).getBoolean("bt", true)

    fun setWifi(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("wifi", on).apply()
        if (!on) Thread { stopEngine() }.start()
    }

    fun setBt(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("bt", on).apply()
        if (!on) disconnectPhones(ctx)
    }

    /** Asks the running engine to quit (it accepts this only from the TV itself). */
    private fun stopEngine() {
        try {
            DatagramSocket().use { s ->
                val q = "FIREIME-QUIT".toByteArray()
                repeat(2) { s.send(DatagramPacket(q, q.size, InetAddress.getByName("127.0.0.1"), Daemon.DISCOVERY_PORT)) }
            }
        } catch (e: Exception) { Log.w(TAG, "stop engine: $e") }
    }

    fun isPhone(d: BluetoothDevice) = try {
        d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE
    } catch (_: SecurityException) { false }

    /** Runs [f] with the HID host profile proxy (phones connected as controllers). */
    @SuppressLint("MissingPermission")
    fun withHidHost(ctx: Context, f: (BluetoothProfile) -> Unit) {
        val a = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        try {
            a.getProfileProxy(ctx.applicationContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    try { f(proxy) } catch (e: Exception) { Log.w(TAG, "hid host: $e") }
                    a.closeProfileProxy(HID_HOST, proxy)
                }
                override fun onServiceDisconnected(profile: Int) {}
            }, HID_HOST)
        } catch (e: Exception) { Log.w(TAG, "hid host proxy: $e") }
    }

    /** Phones currently connected as Bluetooth controllers (async). */
    fun connectedPhones(ctx: Context, cb: (List<BluetoothDevice>) -> Unit) =
        withHidHost(ctx) { p -> cb(p.connectedDevices.filter { isPhone(it) }) }

    private fun disconnect(proxy: BluetoothProfile, d: BluetoothDevice) {
        try {
            proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(proxy, d)
            Log.i(TAG, "disconnected ${d.address}")
        } catch (e: Exception) { Log.w(TAG, "disconnect ${d.address}: $e") }
    }

    fun disconnectPhones(ctx: Context) = withHidHost(ctx) { p -> p.connectedDevices.filter { isPhone(it) }.forEach { disconnect(p, it) } }

    /** Bluetooth turned off on the TV side: a phone that reconnects as controller is dropped again. */
    class Guard : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            if (bt(ctx)) return
            @Suppress("DEPRECATION")
            val d: BluetoothDevice = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (!isPhone(d)) return
            val pending = goAsync()
            // The HID channel opens shortly after the ACL link: drop it once it is up.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                withHidHost(ctx) { p -> if (d in p.connectedDevices) disconnect(p, d); pending.finish() }
            }, 2500)
        }
    }

    /**
     * Read by the engine bootstrap over ADB (`content query --uri content://com.fireime.state/flags`):
     * phones do not start the engine while Wi-Fi is off on the TV.
     */
    class Provider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
            val c = context!!
            return MatrixCursor(arrayOf("wifi", "bt")).apply { addRow(arrayOf(if (wifi(c)) 1 else 0, if (bt(c)) 1 else 0)) }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }
}
