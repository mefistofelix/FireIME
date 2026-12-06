package com.fireime.client.modes

import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.fireime.client.Conn
import com.fireime.client.LinkState
import com.fireime.protocol.Msg

val Bg = Color(0xFF101016)
val Panel = Color(0xFF1E1E28)
val PanelHi = Color(0xFF2C2C3A)
val Accent = Color(0xFFFF8C28)
val AccentDim = Color(0x66FF8C28)
val TextDim = Color(0xFF9A9AAA)

val AppColors = darkColorScheme(primary = Accent, background = Bg, surface = Panel, onPrimary = Color.Black)

/** Base for the full-screen input modes: immersive, screen kept on, shared top bar. */
abstract class ModeActivity : ComponentActivity() {
    abstract val mode: String

    private var wifiLock: WifiManager.WifiLock? = null

    override fun onResume() {
        super.onResume()
        // Keeps the Wi-Fi radio out of power save: avoids 50-200 ms bursts of added latency.
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "fireime:input").apply { setReferenceCounted(false) }
        }
        try { wifiLock?.acquire() } catch (_: Exception) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Deliver touch events as soon as they arrive instead of batching them per frame.
        if (Build.VERSION.SDK_INT >= 30) window.decorView.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                Column(Modifier.fillMaxSize().background(Bg)) {
                    TopBar()
                    Box(Modifier.fillMaxWidth().weight(1f)) { Content() }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        releaseAll()
        try { wifiLock?.release() } catch (_: Exception) {}
    }

    /** Called when leaving the screen: nothing must stay pressed on the TV. */
    open fun releaseAll() {}

    @Composable
    abstract fun Content()

    private fun switchTo(cls: Class<*>) {
        if (cls == this::class.java) return
        startActivity(Intent(this, cls).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        finish()
        overridePendingTransition(0, 0)
    }

    @Composable
    private fun TopBar() {
        val conns by Conn.connections.collectAsState()
        val activeSid by Conn.active.collectAsState()
        val rtt by Conn.rttMs.collectAsState()
        var menu by remember { mutableStateOf(false) }
        val c = activeSid?.let { conns[it] }
        Row(
            Modifier.fillMaxWidth().height(34.dp).background(Color(0xFF0A0A0E)).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BarIcon(Icons.AutoMirrored.Filled.ArrowBack, Color.White) { finish() }
            Box {
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(Panel).clickable { menu = true }
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val dot = when (c?.state) { LinkState.CONNECTED -> Color(0xFF4CD964); LinkState.CONNECTING -> Color(0xFFFFCC00); null -> Color(0xFFFF3B30) }
                    Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(dot))
                    Text(
                        "  " + (if (c == null) "Nessuna TV" else "${Conn.serverName(activeSid)} · P${c.player} · ${c.transport}" +
                            if (rtt >= 0 && c.state == LinkState.CONNECTED) " · ${rtt} ms" else ""),
                        color = Color.White, fontSize = 12.sp, maxLines = 1,
                    )
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    for ((sid, cc) in conns) {
                        DropdownMenuItem(
                            text = { Text("${Conn.serverName(sid)}  (P${cc.player}, ${cc.transport})") },
                            onClick = { Conn.select(sid); menu = false },
                        )
                    }
                    if (conns.isEmpty()) DropdownMenuItem(text = { Text("Collegati dalla schermata principale") }, onClick = { menu = false; finish() })
                }
            }
            Box(Modifier.weight(1f))
            BarIcon(Icons.AutoMirrored.Filled.Undo, TextDim) { Conn.send(Msg.Consumer(0x224)); Conn.send(Msg.Consumer(0)) }
            BarIcon(Icons.Filled.Home, TextDim) { Conn.send(Msg.Consumer(0x223)); Conn.send(Msg.Consumer(0)) }
            Box(Modifier.size(12.dp))
            BarIcon(Icons.Filled.SportsEsports, if (mode == "pad") Accent else TextDim) { switchTo(GamepadActivity::class.java) }
            BarIcon(Icons.Filled.Mouse, if (mode == "mouse") Accent else TextDim) { switchTo(MouseActivity::class.java) }
            BarIcon(Icons.Filled.Keyboard, if (mode == "kb") Accent else TextDim) { switchTo(KeyboardActivity::class.java) }
            BarIcon(Icons.Filled.MusicNote, if (mode == "midi") Accent else TextDim) { switchTo(MidiActivity::class.java) }
        }
    }

    @Composable
    private fun BarIcon(icon: ImageVector, tint: Color, onClick: () -> Unit) {
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp)) }
    }
}

private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
}

/** Draws centered text inside a Canvas. */
fun DrawScope.label(text: String, x: Float, y: Float, size: Float, color: Color) {
    textPaint.textSize = size
    textPaint.color = color.toArgb()
    val fm = textPaint.fontMetrics
    drawContext.canvas.nativeCanvas.drawText(text, x, y - (fm.ascent + fm.descent) / 2f, textPaint)
}
