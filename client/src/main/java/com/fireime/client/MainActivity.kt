package com.fireime.client

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fireime.client.modes.Accent
import com.fireime.client.modes.AppColors
import com.fireime.client.modes.Bg
import com.fireime.client.modes.GamepadActivity
import com.fireime.client.modes.KeyboardActivity
import com.fireime.client.modes.MidiActivity
import com.fireime.client.modes.MouseActivity
import com.fireime.client.modes.Panel
import com.fireime.client.modes.PanelHi
import com.fireime.client.modes.TextDim
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Conn.startBleScan()
        Conn.startBt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val perms = if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (perms.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }) permLauncher.launch(perms)
        setContent { MaterialTheme(colorScheme = AppColors) { Home() } }
    }

    override fun onResume() {
        super.onResume()
        Conn.startBt() // Bluetooth may have been turned on / a TV paired meanwhile
    }

    /** Makes the phone visible so the TV can pair it from its Bluetooth settings. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun pairNewTv() {
        val a = BtHid.adapter() ?: return
        if (!a.isEnabled) { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)); return }
        startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
    }

    private fun open(cls: Class<*>) = startActivity(Intent(this, cls))

    @Composable
    private fun Home() {
        val servers by Conn.servers.collectAsState()
        val conns by Conn.connections.collectAsState()
        val active by Conn.active.collectAsState()
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }

        Column(
            Modifier.fillMaxSize().background(Bg).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("FireIME", color = Accent, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Text("Il telefono diventa joypad, mouse, tastiera e tastiera MIDI per la tua Fire TV.", color = TextDim, fontSize = 14.sp)

            Section("Fire TV trovate")
            if (servers.isEmpty()) {
                Text("Nessuna Fire TV ancora associata. Associala una volta via Bluetooth qui sotto.",
                    color = TextDim, fontSize = 14.sp)
            }
            for (s in servers.values.sortedBy { it.name }) {
                ServerCard(s, conns[s.sid], s.sid == active, now)
            }

            val btStatus by BtHid.status.collectAsState()
            val btHost by BtHid.host.collectAsState()
            var showPair by remember { mutableStateOf(false) }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel)
                    .clickable { showPair = true; try { pairNewTv() } catch (_: Exception) {} }.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.Bluetooth, null, tint = Accent, modifier = Modifier.size(24.dp))
                    Text("Associa una Fire TV via Bluetooth", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    when {
                        btHost != null -> "Collegato come controller Bluetooth."
                        btStatus.isNotEmpty() && btStatus != "Pronto" -> btStatus
                        else -> "Solo la prima volta. Nessuna app o impostazione sviluppatore richiesta sulla TV."
                    },
                    color = TextDim, fontSize = 13.sp,
                )
                if (showPair) Text(
                    "1. Consenti al telefono di essere visibile.\n" +
                        "2. Sulla TV: Impostazioni → Controller e dispositivi Bluetooth → Altri dispositivi Bluetooth → " +
                        "Aggiungi dispositivi Bluetooth.\n" +
                        "3. Scegli «${BtHid.phoneName()}» e conferma il codice su TV e telefono.\n" +
                        "Fatto: da allora il telefono si ricollega da solo.",
                    color = Color.White, fontSize = 13.sp,
                )
            }

            val helper by Conn.helperStatus.collectAsState()
            val ac = active?.let { conns[it] }
            val msg = active?.let { helper[it] }
            if (Prefs.adbEngine && msg != null && ac?.state != LinkState.CONNECTED) {
                Text("⚠ $msg", color = Color(0xFFFFCC00), fontSize = 13.sp,
                    modifier = Modifier.clickable { active?.let { Conn.maybeStartHelper(it, force = true) } })
            }

            Section("Modalità")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ModeTile("Joypad", Icons.Filled.SportsEsports, Modifier.weight(1f)) { open(GamepadActivity::class.java) }
                ModeTile("Mouse", Icons.Filled.Mouse, Modifier.weight(1f)) { open(MouseActivity::class.java) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ModeTile("Tastiera", Icons.Filled.Keyboard, Modifier.weight(1f)) { open(KeyboardActivity::class.java) }
                ModeTile("MIDI", Icons.Filled.MusicNote, Modifier.weight(1f)) { open(MidiActivity::class.java) }
            }

            Section("Impostazioni")
            var name by remember { mutableStateOf(Prefs.name) }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(40); Prefs.name = name },
                label = { Text("Nome di questo telefono (visibile sulla TV)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            var haptic by remember { mutableStateOf(Prefs.hapticKeys) }
            SettingSwitch("Vibrazione alla pressione dei tasti", haptic) { haptic = it; Prefs.hapticKeys = it }
            var rumble by remember { mutableStateOf(Prefs.rumble) }
            SettingSwitch("Vibrazione dai giochi (rumble)", rumble) { rumble = it; Prefs.rumble = it }
            var speed by remember { mutableStateOf(Prefs.mouseSpeed) }
            Text("Velocità mouse: ${"%.1f".format(speed)}", color = Color.White, fontSize = 14.sp)
            Slider(value = speed, onValueChange = { speed = it; Prefs.mouseSpeed = it }, valueRange = 0.5f..4f)
            var adb by remember { mutableStateOf(Prefs.adbEngine) }
            SettingSwitch("Motore avanzato via Wi-Fi (richiede Debug ADB sulla TV; aggiunge rumble)", adb) {
                adb = it; Prefs.adbEngine = it
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    @Composable
    private fun Section(title: String) {
        Text(title.uppercase(), color = TextDim, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
    }

    @Composable
    private fun ServerCard(s: ServerInfo, c: Connection?, isActive: Boolean, now: Long) {
        val wifi = s.wifiOnline(now)
        val ble = s.bleOnline(now) || s.bt != null
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel)
                .border(2.dp, if (isActive && c != null) Accent else Color.Transparent, RoundedCornerShape(14.dp))
                .clickable { if (c == null) Conn.connect(s.sid) else Conn.select(s.sid) }
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Filled.Tv, null, tint = if (wifi || ble) Accent else TextDim, modifier = Modifier.size(32.dp))
            Column(Modifier.weight(1f)) {
                Text(s.name, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                val status = when {
                    c == null -> if (wifi || ble) "Tocca per collegarti" else "Non raggiungibile ora (tocca per riprovare)"
                    c.state == LinkState.CONNECTING -> "Connessione via ${c.transport}…"
                    else -> "Collegato · Giocatore ${c.player} · ${c.transport}" + if (isActive) " · ATTIVA" else " · tocca per usarla"
                }
                Text(status, color = if (c?.state == LinkState.CONNECTED) Color(0xFF4CD964) else TextDim, fontSize = 13.sp)
            }
            Icon(Icons.Filled.Wifi, null, tint = if (wifi) Color.White else PanelHi, modifier = Modifier.size(20.dp))
            Icon(Icons.Filled.Bluetooth, null, tint = if (ble) Color.White else PanelHi, modifier = Modifier.size(20.dp))
            if (c != null) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(18.dp)).clickable { Conn.disconnect(s.sid) }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, "Disconnetti", tint = TextDim)
                }
            }
        }
    }

    @Composable
    private fun ModeTile(title: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
        Column(
            modifier.aspectRatio(1.4f).clip(RoundedCornerShape(16.dp)).background(Panel).clickable(onClick = onClick).padding(12.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(icon, null, tint = Accent, modifier = Modifier.size(44.dp))
            Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    @Composable
    private fun SettingSwitch(text: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(checked = value, onCheckedChange = onChange)
        }
    }
}
