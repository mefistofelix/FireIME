package com.fireime.client.modes

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.fireime.client.BtHid
import com.fireime.client.Conn
import com.fireime.client.Haptics
import com.fireime.client.LinkState
import com.fireime.client.MainActivity
import com.fireime.client.Prefs
import com.fireime.protocol.Msg
import kotlinx.coroutines.delay

val Bg = Color(0xFF101016)
val Panel = Color(0xFF1E1E28)
val PanelHi = Color(0xFF2C2C3A)
val Accent = Color(0xFFFF8C28)
val AccentDim = Color(0x66FF8C28)
val TextDim = Color(0xFF9A9AAA)
val Good = Color(0xFF4CD964)
val Warn = Color(0xFFFFCC00)
val Bad = Color(0xFFFF453A)

val AppColors = darkColorScheme(primary = Accent, background = Bg, surface = Panel, onPrimary = Color.Black)

/**
 * Base for the full-screen input modes: immersive, screen kept on, shared top bar with
 * the TV menu (TVs, pairing, settings), the mode switcher and the TV's own keys.
 */
/** A layout offered inside an input screen. */
data class Variant(val id: String, val label: String, val desc: String)

abstract class ModeActivity : ComponentActivity() {
    abstract val mode: String

    /** Layouts this screen offers (shown as a chip in the top bar). */
    open val variants: List<Variant> = emptyList()
    var variant by mutableStateOf("")
        private set

    /** Called on start and whenever the user picks another layout. */
    open fun onVariantChanged(v: String) {}

    private fun pickVariant(v: String) {
        if (v == variant) return
        releaseAll()
        variant = v
        Prefs.setVariant(mode, v)
        onVariantChanged(v)
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var menuOpen by mutableStateOf(false)

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Conn.startBleScan(); Conn.startBt(); askBluetoothOn()
    }

    companion object {
        private var askedBtOn = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.lastMode = mode
        variant = Prefs.variant(mode)?.takeIf { v -> variants.any { it.id == v } } ?: variants.firstOrNull()?.id ?: ""
        onVariantChanged(variant)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Deliver touch events as soon as they arrive instead of batching them per frame.
        if (Build.VERSION.SDK_INT >= 30) window.decorView.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val perms = if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (perms.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) permLauncher.launch(perms)
        else askBluetoothOn()
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                Column(Modifier.fillMaxSize().background(Bg)) {
                    TopBar()
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        Content()
                        StatusBanner(Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Conn.startBt()
        // Keeps the Wi-Fi radio out of power save: avoids 50-200 ms bursts of added latency.
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "fireime:input").apply { setReferenceCounted(false) }
        }
        try { wifiLock?.acquire() } catch (_: Exception) {}
    }

    override fun onPause() {
        super.onPause()
        releaseAll()
        try { wifiLock?.release() } catch (_: Exception) {}
    }

    /** Bluetooth is how the phone reaches the TV: offer to turn it on once per launch. */
    private fun askBluetoothOn() {
        if (askedBtOn) return
        val a = BtHid.adapter() ?: return
        if (a.isEnabled) return
        askedBtOn = true
        enableBluetooth()
    }

    @SuppressLint("MissingPermission")
    private fun enableBluetooth() {
        try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) {}
    }

    /** Called when leaving the screen: nothing must stay pressed on the TV. */
    open fun releaseAll() {}

    @Composable
    abstract fun Content()

    /** Mode-specific entries for the top bar menu. */
    @Composable
    open fun MenuExtras() {}

    private fun switchTo(cls: Class<*>) {
        if (cls == this::class.java) return
        startActivity(Intent(this, cls).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        finish()
        overridePendingTransition(0, 0)
    }

    private fun openSettings(pair: Boolean = false) {
        menuOpen = false
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_PAIR, pair))
    }

    private fun tvKey(usage: Int) {
        Haptics.tick()
        Conn.send(Msg.Consumer(usage)); Conn.send(Msg.Consumer(0))
    }

    // ------------------------------------------------------------------ top bar

    @Composable
    private fun TopBar() {
        val conns by Conn.connections.collectAsState()
        val activeSid by Conn.active.collectAsState()
        val rtt by Conn.rttMs.collectAsState()
        val c = activeSid?.let { conns[it] }
        BoxWithConstraints(Modifier.fillMaxWidth().background(Color(0xFF0A0A0E))) {
            val wide = maxWidth > 560.dp
            // One slim row (40 dp): icons only, single-line chips, so nothing gets clipped and the input area stays big.
            Row(
                Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // TV / connection menu
                Box(Modifier.weight(1f)) {
                    Row(
                        Modifier.height(32.dp).clip(RoundedCornerShape(10.dp)).background(Panel).clickable { menuOpen = true }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val dot = when (c?.state) { LinkState.CONNECTED -> Good; LinkState.CONNECTING -> Warn; null -> Bad }
                        Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(dot))
                        val name = if (c == null) "Nessuna TV" else Conn.serverName(activeSid)
                        val sub = when {
                            c == null || c.state != LinkState.CONNECTED -> null
                            c.transport == "Bluetooth" -> "BT"
                            rtt >= 0 -> "$rtt ms"
                            else -> null
                        }
                        Text(name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (sub != null && wide) Text(sub, color = TextDim, fontSize = 11.sp, maxLines = 1, softWrap = false)
                        Icon(Icons.Filled.ExpandMore, null, tint = TextDim, modifier = Modifier.size(16.dp))
                    }
                    TvMenu()
                }
                if (variants.isNotEmpty()) VariantChip(wide)
                // Input modes
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(10.dp)).background(Panel).padding(1.dp)) {
                    ModeButton(Icons.Filled.SportsEsports, "Joypad", mode == "pad") { switchTo(GamepadActivity::class.java) }
                    ModeButton(Icons.Filled.Mouse, "Mouse", mode == "mouse") { switchTo(MouseActivity::class.java) }
                    ModeButton(Icons.Filled.Keyboard, "Tastiera", mode == "kb") { switchTo(KeyboardActivity::class.java) }
                    ModeButton(Icons.Filled.MusicNote, "MIDI", mode == "midi") { switchTo(MidiActivity::class.java) }
                }
                // Back / Home of the Fire TV remote (Menu and Play/Pause are in the TV menu)
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF24242F)).padding(1.dp)) {
                    KeyButton(Icons.AutoMirrored.Filled.ArrowBack, "Indietro (tasto della TV)") { tvKey(0x224) }
                    KeyButton(Icons.Filled.Home, "Home (tasto della TV)") { tvKey(0x223) }
                }
            }
        }
    }

    @Composable
    private fun VariantChip(wide: Boolean) {
        var open by remember { mutableStateOf(false) }
        Box {
        val cur = variants.firstOrNull { it.id == variant } ?: variants.first()
            Row(
                Modifier.height(32.dp).clip(RoundedCornerShape(10.dp)).background(Panel).clickable { open = true }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Filled.Dashboard, "Layout", tint = Accent, modifier = Modifier.size(16.dp))
                // On narrow screens (portrait) only the icon: the full name is in the dropdown.
                if (wide) Text(cur.label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, softWrap = false)
                Icon(Icons.Filled.ExpandMore, null, tint = TextDim, modifier = Modifier.size(16.dp))
            }
            DropdownMenu(open, { open = false }, modifier = Modifier.background(Panel).widthIn(min = 300.dp)) {
                MenuHeader("Layout")
                for (v in variants) DropdownMenuItem(
                    text = {
                        Column {
                            Text(v.label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(v.desc, color = TextDim, fontSize = 11.sp)
                        }
                    },
                    trailingIcon = { if (v.id == variant) Icon(Icons.Filled.Check, null, tint = Accent) },
                    onClick = { open = false; pickVariant(v.id) },
                )
            }
        }
    }

    @Composable
    private fun TvMenu() {
        val servers by Conn.servers.collectAsState()
        val conns by Conn.connections.collectAsState()
        val activeSid by Conn.active.collectAsState()
        DropdownMenu(
            expanded = menuOpen, onDismissRequest = { menuOpen = false },
            modifier = Modifier.background(Panel).widthIn(min = 300.dp),
        ) {
            MenuHeader("Fire TV")
            if (servers.isEmpty()) {
                Text("Nessuna Fire TV associata.", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
            for (s in servers.values.sortedBy { it.name }) {
                val cc = conns[s.sid]
                val isActive = s.sid == activeSid && cc != null
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Filled.Tv, null, tint = if (cc?.state == LinkState.CONNECTED) Good else TextDim) },
                    text = {
                        Column {
                            Text(s.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                when (cc?.state) {
                                    LinkState.CONNECTED -> "Collegata via ${cc.transport}"
                                    LinkState.CONNECTING -> "Collegamento via ${cc.transport}…"
                                    null -> if (s.bt != null) "Associata · tocca per collegarti" else "Trovata in rete · tocca per collegarti"
                                },
                                color = TextDim, fontSize = 11.sp,
                            )
                        }
                    },
                    trailingIcon = { if (isActive) Icon(Icons.Filled.Check, null, tint = Accent) },
                    onClick = {
                        if (cc == null) Conn.connect(s.sid) else Conn.select(s.sid)
                        menuOpen = false
                    },
                )
            }
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Filled.Bluetooth, null, tint = Accent) },
                text = { Text("Associa una nuova Fire TV…", color = Color.White, fontSize = 14.sp) },
                onClick = { openSettings(pair = true) },
            )
            HorizontalDivider(color = PanelHi)
            MenuHeader("Collegamento")
            MenuSwitch("Wi-Fi (stick analogici, rumble)", Prefs.adbEngine) { Conn.setWifi(it) }
            MenuSwitch("Bluetooth", Prefs.useBt) { Conn.setBt(it) }
            MenuSwitch("Preferisci Bluetooth se ci sono entrambi", Prefs.preferBt) { Conn.setPreferBt(it) }
            HorizontalDivider(color = PanelHi)
            MenuHeader("Tasti del telecomando")
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Filled.Menu, null, tint = TextDim) },
                text = { Text("Menu (opzioni dell'app sulla TV)", color = Color.White, fontSize = 14.sp) },
                onClick = { menuOpen = false; tvKey(0x40) },
            )
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Filled.PlayArrow, null, tint = TextDim) },
                text = { Text("Play / Pausa", color = Color.White, fontSize = 14.sp) },
                onClick = { menuOpen = false; tvKey(0xCD) },
            )
            HorizontalDivider(color = PanelHi)
            MenuExtras()
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Filled.Settings, null, tint = TextDim) },
                text = { Text("Impostazioni generali", color = Color.White, fontSize = 14.sp) },
                onClick = { openSettings() },
            )
        }
    }

    @Composable
    private fun StatusBanner(modifier: Modifier) {
        val conns by Conn.connections.collectAsState()
        val activeSid by Conn.active.collectAsState()
        var now by remember { mutableLongStateOf(0L) }
        LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
        val c = activeSid?.let { conns[it] }
        if (c?.state == LinkState.CONNECTED) return
        val btOff = now >= 0 && BtHid.adapter()?.isEnabled == false
        val servers by Conn.servers.collectAsState()
        // Seen on Wi-Fi but not paired over Bluetooth (and no optional ADB engine): input cannot reach the TV.
        val notPaired = c != null && servers[activeSid]?.bt == null && !Prefs.adbEngine
        val helper by Conn.helperStatus.collectAsState()
        val wifiMsg = if (Prefs.adbEngine) activeSid?.let { helper[it] } else null
        val (text, action) = when {
            c == null -> "Nessuna TV collegata: tocca per sceglierla o associarla" to { menuOpen = true }
            // Wi-Fi engine status (starting / TV asks to allow debugging / ADB off): tap retries.
            wifiMsg != null -> "Wi-Fi: $wifiMsg" to { activeSid?.let { Conn.maybeStartHelper(it, force = true) }; Unit }
            btOff && Prefs.useBt && servers[activeSid]?.bt != null -> "Bluetooth spento: tocca per attivarlo" to { enableBluetooth() }
            notPaired -> "I tasti non arrivano alla TV: attiva «Input via Wi-Fi» nelle impostazioni o associa il telefono via Bluetooth" to
                { openSettings(pair = true) }
            else -> "Collegamento a ${Conn.serverName(activeSid)}…  (tocca per altre opzioni)" to { menuOpen = true }
        }
        Row(
            modifier.clip(RoundedCornerShape(20.dp)).background(Color(0xEE2A1A10)).clickable { action() }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(if (btOff || c == null || notPaired) Bad else Warn))
            Spacer(Modifier.width(10.dp))
            Text(text, color = Color.White, fontSize = 13.sp)
        }
    }

    @Composable
    private fun ModeButton(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
        Box(
            Modifier.clip(RoundedCornerShape(9.dp)).background(if (selected) Accent else Color.Transparent)
                .clickable(onClick = onClick).width(36.dp).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, label, tint = if (selected) Color.Black else TextDim, modifier = Modifier.size(20.dp)) }
    }

    @Composable
    private fun KeyButton(icon: ImageVector, label: String, onClick: () -> Unit) {
        Box(
            Modifier.clip(RoundedCornerShape(9.dp)).clickable(onClick = onClick).width(36.dp).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(20.dp)) }
    }

    // ------------------------------------------------------------------ menu helpers for modes

    @Composable
    fun MenuHeader(title: String) {
        Text(title.uppercase(), color = TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 4.dp))
    }

    @Composable
    fun MenuSwitch(label: String, initial: Boolean, onChange: (Boolean) -> Unit) {
        var v by remember { mutableStateOf(initial) }
        DropdownMenuItem(
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Switch(checked = v, onCheckedChange = { v = it; onChange(it) })
                }
            },
            onClick = { v = !v; onChange(v) },
        )
    }

    @Composable
    fun MenuSlider(label: String, initial: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
        var v by remember { mutableStateOf(initial) }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).widthIn(min = 260.dp)) {
            Text("$label: ${"%.1f".format(v)}", color = Color.White, fontSize = 14.sp)
            Slider(value = v, onValueChange = { v = it; onChange(it) }, valueRange = range)
        }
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
