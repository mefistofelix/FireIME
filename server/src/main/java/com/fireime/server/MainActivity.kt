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
            text = "Apri l'app FireIME sul telefono (stessa rete Wi-Fi): trova questa TV e attiva tutto da sola."
            textSize = 18f
            setTextColor(Color.LTGRAY)
            setPadding(0, 8, 0, 20)
        })
        status = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE) }
        root.addView(status)
        players = TextView(this).apply { textSize = 18f; setTextColor(Color.rgb(150, 230, 150)); setPadding(0, 20, 0, 20) }
        root.addView(players)
        bleButton = Button(this).apply {
            setOnClickListener { BleService.setEnabled(this@MainActivity, !BleService.enabled(this@MainActivity)) }
        }
        root.addView(bleButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(TextView(this).apply {
            text = "Prima volta: quando il telefono si collega la TV chiede \"Consentire il debug USB?\" → spunta " +
                "\"Consenti sempre\" e premi OK. Serve \"Debug ADB\" attivo in Impostazioni → La mia Fire TV → " +
                "Opzioni sviluppatore. Sulla TV non resta nessuna app in background: il lavoro lo fa un piccolo " +
                "processo nativo (circa 1 MB) che il telefono riavvia da solo dopo un riavvio della TV."
            textSize = 15f
            setTextColor(Color.GRAY)
            setPadding(0, 24, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(root) })
        bleButton.requestFocus()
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
            appendLine("Motore input: " + if (st != null) "attivo (fireimed v${st.optInt("dv")})" else "non avviato — si attiva quando un telefono si collega")
            append("Bluetooth:      " + (ble?.status ?: "spento"))
        }
        val arr = st?.optJSONArray("players")
        players.text = if (arr == null || arr.length() == 0) "Nessun telefono collegato" else
            (0 until arr.length()).joinToString("\n") { i ->
                val p = arr.getJSONObject(i)
                "P${p.optInt("slot")}  ${p.optString("name")}  —  ${p.optString("via")}" +
                    if (p.optBoolean("on")) "  ● collegato" else "  ○ inattivo"
            }
        bleButton.text = if (BleService.enabled(this)) "Bluetooth: ATTIVO (tocca per spegnere)" else "Bluetooth: spento (tocca per attivare)"
    }
}
