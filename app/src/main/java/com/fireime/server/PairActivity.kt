package com.fireime.server

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Pairs a phone as Bluetooth controller from the TV side.
 *
 * Fire OS's own "Add Bluetooth device" screen only lists keyboards, mice, remotes and speakers,
 * so a phone acting as HID controller never shows up there. Here we discover every nearby
 * device, list phones first, and bond with the one chosen: the phone app then connects as
 * controller by itself.
 */
@SuppressLint("MissingPermission")
class PairActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var again: Button
    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var adapter: BluetoothAdapter? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val d = dev(i) ?: return
                    if (d.bondState == BluetoothDevice.BOND_BONDED) return
                    found[d.address] = d
                    render()
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> { status.text = "Cerco telefoni vicini…"; again.isEnabled = false }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    status.text = if (found.isEmpty()) "Nessun telefono trovato. Rendi il telefono visibile e premi «Cerca di nuovo»."
                        else "Scegli il tuo telefono qui sotto."
                    again.isEnabled = true
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = dev(i) ?: return
                    when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                        BluetoothDevice.BOND_BONDING -> status.text = "Associo ${name(d)}… conferma lo stesso codice sulla TV e sul telefono."
                        BluetoothDevice.BOND_BONDED -> {
                            found.remove(d.address)
                            status.text = "✔ ${name(d)} associato. Sul telefono apri FireIME: si collega da solo come controller."
                            render()
                        }
                        BluetoothDevice.BOND_NONE -> status.text = "Associazione con ${name(d)} non riuscita. Riprova."
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun dev(i: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private fun name(d: BluetoothDevice) = d.name ?: d.address

    private fun isPhone(d: BluetoothDevice) = d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(96, 48, 96, 48)
            setBackgroundColor(Color.rgb(18, 18, 24))
        }
        root.addView(TextView(this).apply {
            text = "Associa un telefono via Bluetooth"
            textSize = 28f; setTextColor(Color.rgb(255, 140, 40)); typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "1. Sul telefono apri FireIME → Impostazioni → «Associa una nuova Fire TV» (il telefono diventa visibile).\n" +
                "2. Qui sotto scegli il tuo telefono e conferma il codice su entrambi."
            textSize = 17f; setTextColor(Color.LTGRAY); setPadding(0, 8, 0, 16)
        })
        status = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 0, 0, 12) }
        root.addView(status)
        again = Button(this).apply { text = "Cerca di nuovo"; setOnClickListener { scan() } }
        root.addView(again, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 16, 0, 0) }
        root.addView(list)
        setContentView(ScrollView(this).apply { addView(root) })

        registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        })
        start()
    }

    private fun neededPerms(): Array<String> = if (Build.VERSION.SDK_INT >= 31)
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun start() {
        val missing = neededPerms().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); return }
        val a = adapter
        if (a == null) { status.text = "Questa TV non ha il Bluetooth."; return }
        if (!a.isEnabled) {
            status.text = "Accendo il Bluetooth…"
            try { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2) } catch (_: Exception) {}
            return
        }
        scan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else status.text = "Serve il permesso per cercare i dispositivi Bluetooth vicini."
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2) start()
    }

    private fun scan() {
        val a = adapter ?: return
        found.clear(); render()
        try {
            if (a.isDiscovering) a.cancelDiscovery()
            if (!a.startDiscovery()) status.text = "Impossibile avviare la ricerca Bluetooth."
        } catch (e: Exception) { status.text = "Ricerca Bluetooth non permessa: ${e.message}" }
    }

    private fun render() {
        list.removeAllViews()
        // Phones first, then everything else with a name (some phones report a generic class).
        val items = found.values.filter { isPhone(it) || it.name != null }.sortedBy { if (isPhone(it)) 0 else 1 }
        for (d in items) {
            list.addView(Button(this).apply {
                text = (if (isPhone(d)) "📱  " else "•  ") + name(d)
                textSize = 18f
                isAllCaps = false
                setOnClickListener {
                    try { adapter?.cancelDiscovery() } catch (_: Exception) {}
                    status.text = "Associo ${name(d)}…"
                    if (!d.createBond()) status.text = "Impossibile associare ${name(d)}."
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        if (items.isNotEmpty() && currentFocus == null) list.getChildAt(0).requestFocus()
    }

    override fun onDestroy() {
        try { adapter?.cancelDiscovery() } catch (_: Exception) {}
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        super.onDestroy()
    }
}
