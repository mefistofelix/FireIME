package com.fireime.client.modes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fireime.client.Conn
import com.fireime.client.Haptics
import com.fireime.client.Prefs
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import com.fireime.protocol.Msg

class KeyboardActivity : ModeActivity() {
    override val mode = "kb"
    private val kb = KeyboardController()

    override fun releaseAll() = kb.reset()

    @Composable
    override fun MenuExtras() {
        MenuHeader("Tastiera")
        MenuSwitch("Vibrazione ai tasti", Prefs.hapticKeys) { Prefs.hapticKeys = it }
    }

    @Composable
    override fun Content() {
        var tick by remember { mutableIntStateOf(0) }
        var textMode by remember { mutableStateOf(false) }
        kb.onRedraw = { tick++ }
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { textMode = !textMode },
                    colors = ButtonDefaults.buttonColors(containerColor = if (textMode) Accent else PanelHi,
                        contentColor = if (textMode) Color.Black else Color.White),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(34.dp),
                ) { Text(if (textMode) "✕  Chiudi" else "✎  Scrivi un testo", fontSize = 13.sp) }
                if (textMode) TextEntry(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)))
                else Text("Shift · Ctrl · Alt — tocco: una volta · doppio tocco: bloccato · tieni premuto: combinazione",
                    color = TextDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            Canvas(
                Modifier.fillMaxWidth().weight(1f)
                    .onSizeChanged { kb.layout(it.width.toFloat(), it.height.toFloat()) }
                    .multiTouch { id, x, y, down -> kb.touch(id, x, y, down) },
            ) {
                if (tick < 0) return@Canvas
                kb.draw(this)
            }
        }
    }

    @Composable
    private fun TextEntry(modifier: Modifier) {
        var value by remember { mutableStateOf(TextFieldValue("")) }
        val focus = remember { FocusRequester() }
        val ime = LocalSoftwareKeyboardController.current
        LaunchedEffect(Unit) { focus.requestFocus(); ime?.show() }
        BasicTextField(
            value = value,
            onValueChange = { nv ->
                kb.typeDiff(value.text, nv.text)
                value = if (nv.text.length > 300) TextFieldValue("") else nv
            },
            singleLine = true,
            textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
            cursorBrush = SolidColor(Accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Send, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSend = { kb.tap(HidKeys.ENTER); value = TextFieldValue("") }),
            modifier = modifier.height(36.dp).background(Panel).padding(8.dp).focusRequester(focus),
        )
    }
}

/** On-screen PC keyboard with true multi-key rollover and sticky modifiers. */
class KeyboardController {
    var onRedraw: () -> Unit = {}

    private enum class Mod { OFF, HELD, ONESHOT, LOCKED }

    private data class Placed(val key: HidKeys.Key, val rect: Rect)

    private val placed = ArrayList<Placed>()
    private val ptrKeys = HashMap<Long, HidKeys.Key>()
    private val mods = HashMap<Int, Mod>()
    private val usedWhileHeld = HashSet<Int>()
    private var w = 1f
    private var h = 1f
    private var lastSent: String = ""

    fun layout(width: Float, height: Float) {
        w = width; h = height
        placed.clear()
        val weights = HidKeys.rows.indices.map { if (it == 0) 0.75f else 1f }
        val unitH = h / weights.sum()
        var y = 0f
        for ((ri, row) in HidKeys.rows.withIndex()) {
            val rh = unitH * weights[ri]
            val total = row.sumOf { it.width.toDouble() }.toFloat()
            val unitW = w / total
            var x = 0f
            for (k in row) {
                placed.add(Placed(k, Rect(x, y, x + k.width * unitW, y + rh)))
                x += k.width * unitW
            }
            y += rh
        }
        onRedraw()
    }

    private fun modState(u: Int) = mods[u] ?: Mod.OFF

    private val shiftActive get() = listOf(HidKeys.LSHIFT, HidKeys.RSHIFT).any { modState(it) != Mod.OFF }

    private fun sendState() {
        var bits = 0
        for ((u, s) in mods) if (s != Mod.OFF) bits = bits or HidKeys.modBit(u)
        val keys = ptrKeys.values.map { it.usage }.filter { !HidKeys.isModifier(it) }.distinct().take(6)
        val sig = "$bits:$keys"
        if (sig == lastSent) return
        lastSent = sig
        Conn.send(Msg.Keyboard(bits, keys.toIntArray()))
    }

    fun touch(id: Long, x: Float, y: Float, down: Boolean) {
        val existing = ptrKeys[id]
        if (down && existing == null) {
            val k = placed.firstOrNull { it.rect.contains(Offset(x, y)) }?.key ?: return
            ptrKeys[id] = k
            Haptics.tick()
            if (HidKeys.isModifier(k.usage)) {
                val s = modState(k.usage)
                mods[k.usage] = if (s == Mod.OFF) Mod.HELD else s
                usedWhileHeld.remove(k.usage)
            } else {
                for ((u, s) in mods) if (s == Mod.HELD) usedWhileHeld.add(u)
            }
            sendState()
            onRedraw()
        } else if (!down && existing != null) {
            ptrKeys.remove(id)
            val u = existing.usage
            if (HidKeys.isModifier(u)) {
                mods[u] = when (modState(u)) {
                    Mod.HELD -> if (u in usedWhileHeld) Mod.OFF else Mod.ONESHOT
                    Mod.ONESHOT -> Mod.LOCKED
                    Mod.LOCKED -> Mod.OFF
                    Mod.OFF -> Mod.OFF
                }
                sendState()
            } else {
                sendState()
                // One-shot modifiers apply to a single key.
                var changed = false
                for ((m, s) in mods) if (s == Mod.ONESHOT) { mods[m] = Mod.OFF; changed = true }
                if (changed) sendState()
            }
            onRedraw()
        }
    }

    /** Press and release a single key (used by text entry). */
    fun tap(usage: Int, shift: Boolean = false) {
        val bits = if (shift) HidKeys.modBit(HidKeys.LSHIFT) else 0
        Conn.send(Msg.Keyboard(bits, intArrayOf(usage)))
        Conn.send(Msg.Keyboard(0, IntArray(0)))
        lastSent = ""
    }

    fun typeDiff(old: String, new: String) {
        val common = old.commonPrefixWith(new).length
        repeat(old.length - common) { tap(HidKeys.BKSP) }
        for (c in new.substring(common)) HidKeys.forChar(c)?.let { (u, s) -> tap(u, s) }
    }

    fun reset() {
        ptrKeys.clear(); mods.clear(); lastSent = ""
        Conn.send(Msg.Keyboard(0, IntArray(0)))
        onRedraw()
    }

    fun draw(s: DrawScope) = with(s) {
        val pressed = ptrKeys.values.toSet()
        val shift = shiftActive
        val gap = h * 0.009f
        for ((k, r) in placed) {
            val mod = if (HidKeys.isModifier(k.usage)) modState(k.usage) else Mod.OFF
            val bg = when {
                k in pressed -> Accent
                mod == Mod.LOCKED -> Accent
                mod == Mod.ONESHOT || mod == Mod.HELD -> AccentDim
                HidKeys.isModifier(k.usage) || k.width > 1.2f || k.label.length > 1 -> Color(0xFF262632)
                else -> Color(0xFF34343F)
            }
            val tl = Offset(r.left + gap, r.top + gap)
            val sz = Size(r.width - 2 * gap, r.height - 2 * gap)
            // key "depth": darker bottom edge
            drawRoundRect(Color(0xFF0A0A0E), topLeft = tl + Offset(0f, gap * 0.9f), size = sz, cornerRadius = CornerRadius(h * 0.018f))
            drawRoundRect(bg, topLeft = tl, size = sz, cornerRadius = CornerRadius(h * 0.018f))
            if (mod == Mod.LOCKED) drawCircle(Color.Black, gap * 1.2f, Offset(r.right - gap * 4, r.top + gap * 4))
            val text = when {
                shift && k.shifted != null -> k.shifted
                shift && k.label.length == 1 && k.label[0].isLetter() -> k.label.uppercase()
                else -> k.label
            }
            val size = if (text.length > 2) r.height * 0.26f else r.height * 0.38f
            label(text, r.center.x, r.center.y, size, if (bg == Accent) Color.Black else Color.White)
        }
    }
}
