package com.fireime.client.modes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onSizeChanged
import com.fireime.client.Conn
import com.fireime.client.Haptics
import com.fireime.client.Prefs
import com.fireime.protocol.Msg
import kotlin.math.min

class MidiActivity : ModeActivity() {
    override val mode = "midi"
    override val variants = listOf(
        Variant("pads", "Pad 8×8", "Griglia di note stile Launchpad, in scala o cromatica"),
        Variant("piano", "Pianoforte", "Tasti bianchi e neri, una o due tastiere sovrapposte"),
        Variant("drums", "Batteria", "16 pad grandi col kit General MIDI (canale 10)"),
    )
    private val midi = MidiController()

    override fun onVariantChanged(v: String) = midi.setVariant(v)

    override fun releaseAll() = midi.allNotesOff()

    @Composable
    override fun Content() {
        var tick by remember { mutableIntStateOf(0) }
        midi.onRedraw = { tick++ }
        val servers by Conn.servers.collectAsState()
        val active by Conn.active.collectAsState()
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
            Canvas(
                Modifier.fillMaxSize()
                    .onSizeChanged { midi.layout(it.width.toFloat(), it.height.toFloat()) }
                    .multiTouch { id, x, y, down -> midi.touch(id, x, y, down) },
            ) {
                if (tick < 0) return@Canvas
                midi.draw(this)
            }
            val s = active?.let { servers[it] }
            if (s != null && s.ip == null) {
                androidx.compose.material3.Text(
                    "Il MIDI viaggia via Wi-Fi: apri l'app MIDI sulla TV (es. Fireboard) con il telefono sulla stessa rete.",
                    color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter)
                        .background(Color(0xDD2A1A10)).padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }

    @Composable
    override fun MenuExtras() {
        MenuHeader("MIDI")
        MenuSwitch("Vibrazione sui pad", Prefs.hapticKeys) { Prefs.hapticKeys = it }
    }
}

/** MIDI surfaces: 8×8 pad grid, piano keys (1 or 2 manuals), GM drum pads; shared side panel. */
class MidiController {
    var onRedraw: () -> Unit = {}
    var variant = "pads"
        private set

    private val major = intArrayOf(0, 2, 4, 5, 7, 9, 11)
    private val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val whitePcs = intArrayOf(0, 2, 4, 5, 7, 9, 11)

    /** General MIDI drum kit, top row first. */
    private val drums = listOf(
        listOf(49 to "Crash", 51 to "Ride", 53 to "Campana ride", 55 to "Splash"),
        listOf(50 to "Tom alto", 47 to "Tom medio", 45 to "Tom basso", 41 to "Timpano"),
        listOf(42 to "Charleston chiuso", 46 to "Charleston aperto", 44 to "Charleston pedale", 56 to "Campanaccio"),
        listOf(36 to "Cassa", 38 to "Rullante", 37 to "Bordo", 39 to "Battimani"),
    )
    private val drumColors = listOf(Color(0xFFE0B040), Color(0xFF4A9AE0), Color(0xFF50C0A0), Color(0xFFE05A4A))

    private sealed class Zone {
        data class Note(var note: Int) : Zone()
        data class Btn(val index: Int) : Zone()
        object Bend : Zone()
        object Mod : Zone()
    }

    private val ptrs = HashMap<Long, Zone>()
    private var w = 1f
    private var h = 1f
    private var area = Rect.Zero
    private var cell = 1f
    private val btnRects = ArrayList<Rect>()
    private var bendRect = Rect.Zero
    private var modRect = Rect.Zero

    private var octave = Prefs.midiOctave
    private var channel = Prefs.midiChannel
    private var scale = Prefs.midiScale
    private var dynamicVel = Prefs.midiVelocity
    private var pianoRows = Prefs.midiPianoRows
    private var sustain = false
    private var bend = 0
    private var mod = 0
    private val sounding = HashMap<Int, Int>() // note -> count of fingers

    /** Drums always play on GM channel 10. */
    private val chan get() = if (variant == "drums") 9 else channel

    fun setVariant(v: String) {
        variant = v
        layout(w, h)
    }

    // Buttons: 0 Oct-, 1 Oct+, 2 Ch-, 3 Ch+, 4 layout option, 5 velocity, 6 sustain, 7 panic
    fun layout(width: Float, height: Float) {
        w = width; h = height
        area = if (variant == "pads") {
            val side = min(h, w * 0.66f)
            cell = side / 8f
            Rect(0f, (h - side) / 2f, side, (h + side) / 2f)
        } else Rect(0f, 0f, w * 0.70f, h)
        val px = area.right + w * 0.015f
        val pw = w - px
        val bw = pw * 0.58f
        val rowH = h / 6f
        btnRects.clear()
        btnRects.add(Rect(px, 0f, px + bw / 2, rowH))
        btnRects.add(Rect(px + bw / 2, 0f, px + bw, rowH))
        btnRects.add(Rect(px, rowH, px + bw / 2, rowH * 2))
        btnRects.add(Rect(px + bw / 2, rowH, px + bw, rowH * 2))
        btnRects.add(Rect(px, rowH * 2, px + bw, rowH * 3))
        btnRects.add(Rect(px, rowH * 3, px + bw, rowH * 4))
        btnRects.add(Rect(px, rowH * 4, px + bw, rowH * 5))
        btnRects.add(Rect(px, rowH * 5, px + bw, rowH * 6))
        val sx = px + bw + pw * 0.03f
        val sw = (w - sx) / 2f
        bendRect = Rect(sx, 0f, sx + sw, h)
        modRect = Rect(sx + sw, 0f, w, h)
        onRedraw()
    }

    private val base get() = (36 + octave * 12)

    // ---------------------------------------------------------------- pads

    private fun padNote(row: Int, col: Int): Int {
        val n = if (scale) {
            val idx = col + row * 3
            base + (idx / 7) * 12 + major[idx % 7]
        } else {
            base + col + row * 5
        }
        return n.coerceIn(0, 127)
    }

    // ---------------------------------------------------------------- piano

    private fun pianoRowRect(r: Int): Rect { // r = 0 bottom manual
        val rh = area.height / pianoRows
        val top = area.bottom - (r + 1) * rh
        return Rect(area.left, top + h * 0.01f, area.right, top + rh - h * 0.01f)
    }

    private fun whiteRect(row: Rect, i: Int): Rect {
        val ww = row.width / 14f
        return Rect(row.left + i * ww, row.top, row.left + (i + 1) * ww, row.bottom)
    }

    /** Black key to the right of white key i (if any). */
    private fun blackRect(row: Rect, i: Int): Rect? {
        val pc = whitePcs[i % 7]
        if (pc == 4 || pc == 11 || i == 13) return null
        val ww = row.width / 14f
        val cx = row.left + (i + 1) * ww
        return Rect(cx - ww * 0.31f, row.top, cx + ww * 0.31f, row.top + row.height * 0.6f)
    }

    private fun pianoNoteAt(p: Offset): Int? {
        for (r in 0 until pianoRows) {
            val row = pianoRowRect(r)
            if (!row.contains(p)) continue
            val rowBase = base + r * 24
            for (i in 0 until 14) blackRect(row, i)?.let { if (it.contains(p)) return (rowBase + (i / 7) * 12 + whitePcs[i % 7] + 1).coerceIn(0, 127) }
            val i = ((p.x - row.left) / (row.width / 14f)).toInt().coerceIn(0, 13)
            return (rowBase + (i / 7) * 12 + whitePcs[i % 7]).coerceIn(0, 127)
        }
        return null
    }

    // ---------------------------------------------------------------- drums

    private fun drumRect(row: Int, col: Int): Rect {
        val cw = area.width / 4f; val ch = area.height / 4f
        return Rect(area.left + col * cw, area.top + row * ch, area.left + (col + 1) * cw, area.top + (row + 1) * ch)
    }

    // ---------------------------------------------------------------- input

    private fun noteAt(p: Offset): Int? = when (variant) {
        "piano" -> pianoNoteAt(p)
        "drums" -> if (!area.contains(p)) null else {
            val col = ((p.x - area.left) / (area.width / 4f)).toInt().coerceIn(0, 3)
            val row = ((p.y - area.top) / (area.height / 4f)).toInt().coerceIn(0, 3)
            drums[row][col].first
        }
        else -> if (!area.contains(p)) null else {
            val col = ((p.x - area.left) / cell).toInt().coerceIn(0, 7)
            val rowFromTop = ((p.y - area.top) / cell).toInt().coerceIn(0, 7)
            padNote(7 - rowFromTop, col)
        }
    }

    /** Dynamic velocity: hitting near the top of a pad/key plays louder. */
    private fun velocityAt(p: Offset): Int {
        if (!dynamicVel) return 100
        val unit = when (variant) {
            "piano" -> area.height / pianoRows
            "drums" -> area.height / 4f
            else -> cell
        }
        val inCell = ((p.y - area.top) % unit) / unit // 0 top .. 1 bottom
        return (127 - inCell * 80).toInt().coerceIn(30, 127)
    }

    private fun midi(vararg b: Int) = Conn.send(Msg.Midi(ByteArray(b.size) { b[it].toByte() }))

    private fun noteOn(n: Int, vel: Int) {
        val c = sounding[n] ?: 0
        if (c > 0) midi(0x80 or chan, n, 0)
        sounding[n] = c + 1
        midi(0x90 or chan, n, vel)
    }

    private fun noteOff(n: Int) {
        val c = (sounding[n] ?: 0) - 1
        if (c <= 0) { sounding.remove(n); midi(0x80 or chan, n, 0) } else sounding[n] = c
    }

    fun touch(id: Long, x: Float, y: Float, down: Boolean) {
        val p = Offset(x, y)
        val z = ptrs[id]
        if (down && z == null) {
            val n = noteAt(p)
            when {
                n != null -> { ptrs[id] = Zone.Note(n); noteOn(n, velocityAt(p)); Haptics.tick() }
                bendRect.contains(p) -> { ptrs[id] = Zone.Bend; setBend(p) }
                modRect.contains(p) -> { ptrs[id] = Zone.Mod; setMod(p) }
                else -> {
                    val i = btnRects.indexOfFirst { it.contains(p) }
                    if (i >= 0) { ptrs[id] = Zone.Btn(i); pressButton(i); Haptics.tick() }
                }
            }
        } else if (down && z != null) {
            when (z) {
                is Zone.Note -> {
                    val n = noteAt(p) ?: return
                    // Glide across pads/keys; drums only retrigger on a new pad too.
                    if (n != z.note) { noteOff(z.note); z.note = n; noteOn(n, velocityAt(p)); Haptics.tick() }
                }
                Zone.Bend -> setBend(p)
                Zone.Mod -> setMod(p)
                is Zone.Btn -> {}
            }
        } else if (!down && z != null) {
            ptrs.remove(id)
            when (z) {
                is Zone.Note -> noteOff(z.note)
                Zone.Bend -> { bend = 0; sendBend() }
                is Zone.Btn -> if (z.index == 6) { sustain = false; midi(0xB0 or chan, 64, 0) }
                Zone.Mod -> {}
            }
        }
        onRedraw()
    }

    private fun setBend(p: Offset) {
        val v = ((bendRect.center.y - p.y) / (bendRect.height / 2f)).coerceIn(-1f, 1f)
        val nb = (v * 8191).toInt()
        if (nb != bend) { bend = nb; sendBend() }
    }

    private fun sendBend() {
        val v = (bend + 8192).coerceIn(0, 16383)
        midi(0xE0 or chan, v and 0x7F, v shr 7)
    }

    private fun setMod(p: Offset) {
        val v = ((modRect.bottom - p.y) / modRect.height * 127).toInt().coerceIn(0, 127)
        if (v != mod) { mod = v; midi(0xB0 or chan, 1, v) }
    }

    private fun pressButton(i: Int) {
        val drumsOn = variant == "drums"
        when (i) {
            0 -> if (!drumsOn) { allNotesOff(); octave = (octave - 1).coerceAtLeast(-3); Prefs.midiOctave = octave }
            1 -> if (!drumsOn) { allNotesOff(); octave = (octave + 1).coerceAtMost(if (variant == "piano") 4 - pianoRows * 2 + 2 else 5); Prefs.midiOctave = octave }
            2 -> if (!drumsOn) { allNotesOff(); channel = (channel + 15) % 16; Prefs.midiChannel = channel }
            3 -> if (!drumsOn) { allNotesOff(); channel = (channel + 1) % 16; Prefs.midiChannel = channel }
            4 -> when (variant) {
                "pads" -> { allNotesOff(); scale = !scale; Prefs.midiScale = scale }
                "piano" -> { allNotesOff(); pianoRows = if (pianoRows == 2) 1 else 2; Prefs.midiPianoRows = pianoRows }
            }
            5 -> { dynamicVel = !dynamicVel; Prefs.midiVelocity = dynamicVel }
            6 -> { sustain = true; midi(0xB0 or chan, 64, 127) }
            7 -> allNotesOff()
        }
    }

    fun allNotesOff() {
        for (n in sounding.keys) midi(0x80 or chan, n, 0)
        sounding.clear()
        ptrs.entries.removeAll { it.value is Zone.Note }
        midi(0xB0 or chan, 123, 0)
        if (sustain) { sustain = false; midi(0xB0 or chan, 64, 0) }
        onRedraw()
    }

    private fun noteName(n: Int) = names[n % 12] + (n / 12 - 1)

    // ---------------------------------------------------------------- drawing

    fun draw(s: DrawScope) = with(s) {
        when (variant) {
            "piano" -> drawPiano()
            "drums" -> drawDrums()
            else -> drawPads()
        }
        val drumsOn = variant == "drums"
        val labels = listOf(
            "Ottava −", "Ottava +", "Canale −", "Canale +",
            when (variant) {
                "piano" -> (if (pianoRows == 2) "2 tastiere" else "1 tastiera") + " · da ${noteName(base)} · Can ${channel + 1}"
                "drums" -> "Batteria GM · canale 10"
                else -> (if (scale) "Do maggiore" else "Cromatico") + " · da ${noteName(base)} · Can ${channel + 1}"
            },
            if (dynamicVel) "Velocity: dinamica" else "Velocity: fissa",
            "SUSTAIN", "Stop note",
        )
        for ((i, r) in btnRects.withIndex()) {
            val disabled = drumsOn && i <= 4
            val on = !disabled && ((i == 6 && sustain) || ptrs.values.any { it is Zone.Btn && it.index == i })
            val g = h * 0.01f
            val bg = when { on -> Accent; i == 4 -> Color(0xFF26263A); i == 7 -> Color(0xFF3A1E1E); else -> PanelHi }
            drawRoundRect(if (disabled) Panel else bg, topLeft = Offset(r.left + g, r.top + g), size = Size(r.width - 2 * g, r.height - 2 * g),
                cornerRadius = CornerRadius(g * 2.5f))
            label(labels[i], r.center.x, r.center.y, min(r.height * 0.24f, r.width * 0.11f),
                if (on) Color.Black else if (disabled) Color(0xFF55555F) else Color.White)
        }
        drawSlider(bendRect, (bend / 8191f + 1f) / 2f, "PITCH")
        drawSlider(modRect, mod / 127f, "MOD")
    }

    private fun DrawScope.drawPads() {
        val gap = cell * 0.06f
        for (row in 0 until 8) for (col in 0 until 8) {
            val n = padNote(row, col)
            val left = area.left + col * cell
            val top = area.top + (7 - row) * cell
            val pc = n % 12
            val on = sounding.containsKey(n)
            val color = when {
                on -> Color(0xFFFFE070)
                pc == 0 -> Accent
                scale || pc in major -> Color(0xFF3A3A4E)
                else -> Panel
            }
            drawRoundRect(color, topLeft = Offset(left + gap, top + gap), size = Size(cell - 2 * gap, cell - 2 * gap),
                cornerRadius = CornerRadius(cell * 0.12f))
            label(noteName(n), left + cell / 2, top + cell / 2, cell * 0.2f, if (on || pc == 0) Color.Black else TextDim)
        }
    }

    private fun DrawScope.drawPiano() {
        for (r in 0 until pianoRows) {
            val row = pianoRowRect(r)
            val rowBase = base + r * 24
            val g = row.width / 14f * 0.04f
            for (i in 0 until 14) {
                val n = rowBase + (i / 7) * 12 + whitePcs[i % 7]
                val k = whiteRect(row, i)
                val on = sounding.containsKey(n)
                drawRoundRect(if (on) Accent else Color(0xFFEDEDF2), topLeft = Offset(k.left + g, k.top), size = Size(k.width - 2 * g, k.height),
                    cornerRadius = CornerRadius(g * 3))
                if (whitePcs[i % 7] == 0) label(noteName(n), k.center.x, k.bottom - k.height * 0.08f, k.width * 0.28f, Color(0xFF555560))
            }
            for (i in 0 until 14) {
                val b = blackRect(row, i) ?: continue
                val n = rowBase + (i / 7) * 12 + whitePcs[i % 7] + 1
                val on = sounding.containsKey(n)
                drawRoundRect(if (on) Accent else Color(0xFF15151C), topLeft = b.topLeft, size = b.size, cornerRadius = CornerRadius(g * 2))
            }
        }
    }

    private fun DrawScope.drawDrums() {
        val g = min(area.width, area.height) * 0.012f
        for (row in 0 until 4) for (col in 0 until 4) {
            val (n, name) = drums[row][col]
            val r = drumRect(row, col)
            val on = sounding.containsKey(n)
            val c = drumColors[row]
            drawRoundRect(if (on) c else c.copy(alpha = 0.22f), topLeft = Offset(r.left + g, r.top + g), size = Size(r.width - 2 * g, r.height - 2 * g),
                cornerRadius = CornerRadius(g * 4))
            drawRoundRect(c, topLeft = Offset(r.left + g, r.top + g), size = Size(r.width - 2 * g, r.height - 2 * g),
                cornerRadius = CornerRadius(g * 4), style = androidx.compose.ui.graphics.drawscope.Stroke(g * 0.5f))
            label(name, r.center.x, r.center.y, min(r.height * 0.15f, r.width / (name.length * 0.55f + 1f)), if (on) Color.Black else Color.White)
        }
    }

    private fun DrawScope.drawSlider(r: Rect, v: Float, name: String) {
        val g = r.width * 0.12f
        drawRoundRect(Panel, topLeft = Offset(r.left + g, r.top + g), size = Size(r.width - 2 * g, r.height - 2 * g), cornerRadius = CornerRadius(g))
        val y = r.bottom - g - (r.height - 2 * g) * v
        drawRoundRect(Accent, topLeft = Offset(r.left + g, y - g), size = Size(r.width - 2 * g, g * 2), cornerRadius = CornerRadius(g))
        label(name, r.center.x, r.top + g * 3, r.width * 0.2f, TextDim)
    }
}
