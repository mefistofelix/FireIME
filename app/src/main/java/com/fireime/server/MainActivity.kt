package com.fireime.server

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.NetworkInterface

/** Status screen on the TV. Nothing needs configuring: phones find the TV and start the daemon. */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var players: TextView
    private lateinit var bleButton: Button
    private lateinit var pairButton: Button
    private lateinit var wifiButton: Button
    private lateinit var btButton: Button
    @Volatile private var btPhones: List<String> = emptyList()
    private lateinit var responder: Daemon.Responder
    @Volatile private var visible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        responder = Daemon.Responder(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(96, 56, 96, 56)
            setBackgroundColor(Color.rgb(18, 18, 24))
        }
        root.addView(TextView(this).apply {
            text = "FireIME"
            textSize = 34f
            setTextColor(Color.rgb(255, 140, 40))
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "I telefoni si collegano via Wi-Fi e/o via Bluetooth: scegli qui cosa accetta questa TV.\n" +
                "• Wi-Fi: serve il Debug ADB attivo (una volta sola, Opzioni sviluppatore). Il motore di input parte una " +
                "volta a ogni accensione della TV; poi i telefoni usano solo il Wi-Fi. Stick analogici e rumble.\n" +
                "• Bluetooth: associa il telefono qui (il menu Bluetooth di Fire TV non mostra i telefoni). Niente ADB.\n" +
                "La tastiera MIDI arriva sempre via Wi-Fi come dispositivo \"FireIME Wireless MIDI\"."
            textSize = 16f
            setTextColor(Color.LTGRAY)
            setPadding(0, 8, 0, 16)
        })
        val wrap = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        wifiButton = Button(this).apply {
            isAllCaps = false
            setOnClickListener { ServerState.setWifi(this@MainActivity, !ServerState.wifi(this@MainActivity)); render(Daemon.lastStatus) }
        }
        root.addView(wifiButton, wrap)
        btButton = Button(this).apply {
            isAllCaps = false
            setOnClickListener { ServerState.setBt(this@MainActivity, !ServerState.bt(this@MainActivity)); render(Daemon.lastStatus) }
        }
        root.addView(btButton, wrap)
        pairButton = Button(this).apply {
            isAllCaps = false
            text = "Associa un telefono via Bluetooth…"
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, PairActivity::class.java)) }
        }
        root.addView(pairButton, wrap)
        status = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 20, 0, 0) }
        root.addView(status)
        players = TextView(this).apply { textSize = 18f; setTextColor(Color.rgb(150, 230, 150)); setPadding(0, 20, 0, 20) }
        root.addView(players)
        bleButton = Button(this).apply {
            isAllCaps = false
            setOnClickListener { BleService.setEnabled(this@MainActivity, !BleService.enabled(this@MainActivity)) }
        }
        root.addView(bleButton, wrap)
        root.addView(TextView(this).apply {
            text = "Il ponte BLE serve solo ai telefoni fuori dal Wi-Fi della TV. " +
                "Normalmente non serve: lascialo spento."
            textSize = 15f
            setTextColor(Color.GRAY)
            setPadding(0, 24, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(root) })
        wifiButton.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        responder.start()
        poll()
    }

    override fun onStop() {
        visible = false
        responder.stop()
        super.onStop()
    }

    private fun poll() {
        Thread {
            val st = Daemon.query()
            handler.post { render(st); if (visible) handler.postDelayed({ poll() }, 1000) }
        }.start()
        // Phones connected as Bluetooth controllers (answers asynchronously).
        ServerState.connectedPhones(this) { list -> btPhones = list.map { d -> try { d.name ?: d.address } catch (_: SecurityException) { d.address } } }
    }

    private fun render(st: org.json.JSONObject?) {
        val ips = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .filter { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }
                .joinToString { it.hostAddress ?: "" }
        } catch (e: Exception) { "?" }
        val wifiOn = ServerState.wifi(this)
        val btOn = ServerState.bt(this)
        wifiButton.text = if (wifiOn) "Wi-Fi: ATTIVO  (premi per disattivare)" else "Wi-Fi: disattivato  (premi per attivare)"
        btButton.text = if (btOn) "Bluetooth: ATTIVO  (premi per disattivare)" else "Bluetooth: disattivato  (premi per attivare)"
        pairButton.isEnabled = btOn
        val ble = BleService.ble
        status.text = buildString {
            appendLine("Nome:          ${Daemon.deviceName(this@MainActivity)}")
            appendLine("Indirizzo:      $ips")
            appendLine("Motore Wi-Fi:  " + when {
                st != null -> "attivo (fireimed v${st.optInt("dv")})"
                !wifiOn -> "spento (Wi-Fi disattivato)"
                else -> "in attesa: parte quando un telefono si collega via Wi-Fi (serve Debug ADB)"
            })
            if (ble != null) append("Ponte BLE:      " + ble.status)
        }
        val lines = mutableListOf<String>()
        val arr = st?.optJSONArray("players")
        if (arr != null) for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            lines += "P${p.optInt("slot")}  ${p.optString("name")}  —  ${p.optString("via")}" +
                if (p.optBoolean("on")) "  ● collegato" else "  ○ inattivo"
        }
        if (btOn) for (n in btPhones) lines += "$n  —  Bluetooth  ● collegato"
        players.text = if (lines.isEmpty()) "Nessun telefono collegato" else lines.joinToString("\n")
        bleButton.text = if (BleService.enabled(this)) "Ponte BLE: ATTIVO (premi per spegnere)"
            else "Ponte BLE: spento (premi per attivare)"
    }
}
