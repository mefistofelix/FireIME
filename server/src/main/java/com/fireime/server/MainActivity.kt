package com.fireime.server

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.NetworkInterface

/** Status screen shown on the TV. Nothing has to be configured here: it is informational. */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var players: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        HubService.start(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(96, 64, 96, 64)
            setBackgroundColor(Color.rgb(18, 18, 24))
        }
        root.addView(TextView(this).apply {
            text = "FireIME Server"
            textSize = 34f
            setTextColor(Color.rgb(255, 140, 40))
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Apri l'app FireIME sul telefono: questa TV comparirà automaticamente (Wi-Fi e Bluetooth)."
            textSize = 18f
            setTextColor(Color.LTGRAY)
            setPadding(0, 8, 0, 24)
        })
        status = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE) }
        root.addView(status)
        players = TextView(this).apply { textSize = 18f; setTextColor(Color.rgb(150, 230, 150)); setPadding(0, 24, 0, 24) }
        root.addView(players)

        root.addView(TextView(this).apply {
            text = "Prima volta: quando un telefono si collega, la TV chiede \"Consentire il debug USB?\". " +
                "Spunta \"Consenti sempre da questo computer\" e premi OK: serve a creare joypad, mouse e tastiera " +
                "virtuali. Richiede \"Debug ADB\" attivo in Impostazioni → La mia Fire TV → Opzioni sviluppatore."
            textSize = 16f
            setTextColor(Color.GRAY)
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private val refresh = object : Runnable {
        override fun run() {
            val ips = try {
                NetworkInterface.getNetworkInterfaces().toList()
                    .flatMap { it.inetAddresses.toList() }
                    .filter { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }
                    .joinToString { it.hostAddress ?: "" }
            } catch (e: Exception) { "?" }
            status.text = buildString {
                appendLine("Nome:            ${Hub.serverName}")
                appendLine("Indirizzo:        $ips")
                appendLine("Wi-Fi (TCP):     ${Hub.tcpStatus}")
                appendLine("Bluetooth LE:    ${Hub.bleStatus}")
                appendLine("Input virtuale:  ${Hub.bridge.status}")
                append("Servizio:          ${if (HubService.running) "attivo" else "fermo"}")
            }
            val list = Hub.players.values.sortedBy { it.slot }
            players.text = if (list.isEmpty()) "Nessun telefono collegato" else list.joinToString("\n") { p ->
                val via = p.links.joinToString { "${it.transport} ${it.address}" }.ifEmpty { "disconnesso" }
                "P${p.slot}  ${p.name}  —  $via  ${if (p.lastKind.isNotEmpty()) "· ${p.lastKind}" else ""}"
            }
            handler.postDelayed(this, 1000)
        }
    }
}
