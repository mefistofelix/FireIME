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
            text = "I telefoni si collegano in due modi, entrambi sempre disponibili:\n" +
                "• Wi-Fi: con il Debug ADB attivo (una volta sola, Opzioni sviluppatore). Il motore di input parte una " +
                "volta a ogni accensione della TV; poi tutti i telefoni usano solo il Wi-Fi.\n" +
                "• Bluetooth: associa il telefono con il pulsante qui sotto (il menu Bluetooth di Fire TV non mostra i telefoni).\n" +
                "La tastiera MIDI arriva via Wi-Fi come dispositivo \"FireIME Wireless MIDI\"."
            textSize = 17f
            setTextColor(Color.LTGRAY)
            setPadding(0, 8, 0, 16)
        })
        pairButton = Button(this).apply {
            text = "Associa un telefono via Bluetooth"
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, PairActivity::class.java)) }
        }
        root.addView(pairButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        status = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE) }
        root.addView(status)
        players = TextView(this).apply { textSize = 18f; setTextColor(Color.rgb(150, 230, 150)); setPadding(0, 20, 0, 20) }
        root.addView(players)
        bleButton = Button(this).apply {
            setOnClickListener { BleService.setEnabled(this@MainActivity, !BleService.enabled(this@MainActivity)) }
        }
        root.addView(bleButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(TextView(this).apply {
            text = "Il ponte BLE serve solo ai telefoni fuori dal Wi-Fi della TV. " +
                "Normalmente non serve: lascialo spento."
            textSize = 15f
            setTextColor(Color.GRAY)
            setPadding(0, 24, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(root) })
        pairButton.requestFocus()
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
    }

    private fun render(st: org.json.JSONObject?) {
        val ips = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .filter { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }
                .joinToString { it.hostAddress ?: "" }
        } catch (e: Exception) { "?" }
        val ble = BleService.ble
        status.text = buildString {
            appendLine("Nome:          ${Daemon.deviceName(this@MainActivity)}")
            appendLine("Indirizzo:      $ips")
            appendLine("Motore input: " + if (st != null) "attivo (fireimed v${st.optInt("dv")})" else "non attivo: parte quando un telefono si collega via Wi-Fi (serve Debug ADB)")
            append("Bluetooth:      " + (ble?.status ?: "spento"))
        }
        val arr = st?.optJSONArray("players")
        players.text = if (arr == null || arr.length() == 0) "Nessun telefono collegato" else
            (0 until arr.length()).joinToString("\n") { i ->
                val p = arr.getJSONObject(i)
                "P${p.optInt("slot")}  ${p.optString("name")}  —  ${p.optString("via")}" +
                    if (p.optBoolean("on")) "  ● collegato" else "  ○ inattivo"
            }
        bleButton.text = if (BleService.enabled(this)) "Ponte BLE per motore avanzato: ATTIVO (tocca per spegnere)"
            else "Ponte BLE per motore avanzato: spento (tocca per attivare)"
    }
}
