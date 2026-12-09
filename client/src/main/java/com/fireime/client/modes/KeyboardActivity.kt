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
import kotlin.math.hypot
import kotlin.math.min

class KeyboardActivity : ModeActivity() {
    override val mode = "kb"
    override val variants = listOf(
        Variant("full", "Completa", "Tastiera PC intera con tasti F e frecce"),
        Variant("compact", "Compatta", "Solo lettere e numeri, tasti più grandi"),
        Variant("game", "Giochi PC", "WASD a sinistra, visuale col mouse a destra"),
        Variant("num", "Numeri e F1–F12", "Tastierino numerico, tasti funzione, navigazione"),
    )
    private val kb = KeyboardController()

    override fun onVariantChanged(v: String) = kb.setVariant(v)

    override fun releaseAll() = kb.reset()

    @Composable
    override fun MenuExtras() {
        MenuHeader("Tastiera")
        if (variant == "game") MenuSlider("Velocità visuale", Prefs.mouseSpeed, 0.5f..4f) { Prefs.mouseSpeed = it }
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
                else Text(
                    if (variant == "game") "Shift · Ctrl · Alt restano premuti finché li tieni · a destra: muovi la visuale, tocca per sparare"
                    else "Shift · Ctrl · Alt — tocco: una volta · doppio tocco: bloccato · tieni premuto: combinazione",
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

/** On-screen PC keyboard with true multi-key rollover, sticky modifiers and (gaming layout) a mouse-look area. */
class KeyboardController {
    var onRedraw: () -> Unit = {}
    var variant = "full"
        private set

    private enum class Mod { OFF, HELD, ONESHOT, LOCKED }

    private data class Placed(val key: HidKeys.Key, val rect: Rect)

    private class Look(val zone: Int, var last: Offset, val t0: Long, var moved: Float = 0f)

    private val placed = ArrayList<Placed>()
    private val ptrKeys = HashMap<Long, HidKeys.Key>()
    private val mods = HashMap<Int, Mod>()
    private val usedWhileHeld = HashSet<Int>()
    private var w = 1f
    private var h = 1f
    private var lastSent: String = ""

    // Gaming layout: mouse look pad + two buttons on the right.
    private var lookRect = Rect.Zero
    private var lBtn = Rect.Zero
    private var rBtn = Rect.Zero
    private val looks = HashMap<Long, Look>()
    private var mouseButtons = 0
    private var accX = 0f
    private var accY = 0f

    /** In the gaming layout modifiers behave like plain keys (held only while the finger is down). */
    private val sticky get() = variant != "game"

    fun setVariant(v: String) {
        variant = v
        ptrKeys.clear(); mods.clear(); looks.clear(); mouseButtons = 0; lastSent = ""
        layout(w, h)
    }

    fun layout(width: Float, height: Float) {
        w = width; h = height
        placed.clear()
        val rows = HidKeys.layout(variant)
        val kbW = if (variant == "game") w * 0.56f else w
        val weights = rows.indices.map { if (it == 0 && variant == "full") 0.75f else 1f }
        val unitH = h / weights.sum()
        var y = 0f
        for ((ri, row) in rows.withIndex()) {
            val rh = unitH * weights[ri]
            val total = row.sumOf { it.width.toDouble() }.toFloat()
            val unitW = kbW / total
            var x = 0f
            for (k in row) {
                if (k.usage != 0) placed.add(Placed(k, Rect(x, y, x + k.width * unitW, y + rh)))
                x += k.width * unitW
            }
            y += rh
        }
        if (variant == "game") {
            val gx = kbW + w * 0.015f
            lookRect = Rect(gx, 0f, w, h * 0.76f)
            lBtn = Rect(gx, h * 0.78f, (gx + w) / 2f, h)
            rBtn = Rect((gx + w) / 2f, h * 0.78f, w, h)
        } else {
            lookRect = Rect.Zero; lBtn = Rect.Zero; rBtn = Rect.Zero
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

    private fun sendMouse(dx: Int = 0, dy: Int = 0) = Conn.send(Msg.Mouse(mouseButtons, dx, dy, 0, 0))

    /** Mouse-look handling for the gaming layout. Returns true if the pointer belongs to it. */
    private fun lookTouch(id: Long, p: Offset, down: Boolean): Boolean {
        if (lookRect == Rect.Zero) return false
        val now = System.currentTimeMillis()
        val lp = looks[id]
        if (lp == null) {
            if (!down || id in ptrKeys) return false
            val z = when { lookRect.contains(p) -> 0; lBtn.contains(p) -> 1; rBtn.contains(p) -> 2; else -> return false }
            looks[id] = Look(z, p, now)
            if (z != 0) { mouseButtons = mouseButtons or z; Haptics.tick(); sendMouse() }
            onRedraw()
            return true
        }
        if (down) {
            val d = p - lp.last
            lp.last = p
            lp.moved += hypot(d.x, d.y)
            accX += d.x * Prefs.mouseSpeed * 1.3f; accY += d.y * Prefs.mouseSpeed * 1.3f
            val ix = accX.toInt(); val iy = accY.toInt()
            if (ix != 0 || iy != 0) { accX -= ix; accY -= iy; sendMouse(ix, iy) }
            return true
        }
        looks.remove(id)
        if (lp.zone != 0) { mouseButtons = mouseButtons and lp.zone.inv(); sendMouse() }
        else if (now - lp.t0 < 220 && lp.moved < h * 0.02f) {
            // Quick tap on the look area = left click (shoot).
            Haptics.tick()
            Conn.send(Msg.Mouse(mouseButtons or 1, 0, 0, 0, 0)); sendMouse()
        }
        onRedraw()
        return true
    }

    fun touch(id: Long, x: Float, y: Float, down: Boolean) {
        if (lookTouch(id, Offset(x, y), down)) return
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
                mods[u] = if (!sticky) Mod.OFF else when (modState(u)) {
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
        if (looks.isNotEmpty() || mouseButtons != 0) { looks.clear(); mouseButtons = 0; sendMouse() }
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
                variant == "game" && k.label.length == 1 && k.label[0] in "wasd" -> Color(0xFF3A3450)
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
                k.usage == HidKeys.SPACE && k.label.isEmpty() -> "spazio"
                shift && k.shifted != null -> k.shifted
                shift && k.label.length == 1 && k.label[0].isLetter() -> k.label.uppercase()
                variant == "game" && k.label.length == 1 && k.label[0].isLetter() -> k.label.uppercase()
                else -> k.label
            }
            val size = min(if (text.length > 2) r.height * 0.26f else r.height * 0.38f, r.width / (text.length * 0.6f + 0.4f))
            label(text, r.center.x, r.center.y, size,
                if (bg == Accent) Color.Black else if (k.label.isEmpty()) TextDim else Color.White)
        }
        if (lookRect != Rect.Zero) {
            val corner = CornerRadius(h * 0.04f)
            val looking = looks.values.any { it.zone == 0 }
            drawRoundRect(if (looking) Color(0xFF2A2230) else Panel, topLeft = lookRect.topLeft + Offset(gap, gap),
                size = Size(lookRect.width - 2 * gap, lookRect.height - 2 * gap), cornerRadius = corner)
            if (!looking) {
                label("Trascina: visuale", lookRect.center.x, lookRect.center.y - h * 0.03f, h * 0.045f, TextDim)
                label("tocco veloce: spara (click)", lookRect.center.x, lookRect.center.y + h * 0.04f, h * 0.032f, Color(0xFF6A6A7A))
            }
            for (l in looks.values) if (l.zone == 0) drawCircle(AccentDim, h * 0.06f, l.last)
            for ((r, m, name) in listOf(Triple(lBtn, 1, "Click sx"), Triple(rBtn, 2, "Click dx"))) {
                val on = mouseButtons and m != 0
                drawRoundRect(if (on) Accent else PanelHi, topLeft = r.topLeft + Offset(gap, gap),
                    size = Size(r.width - 2 * gap, r.height - 2 * gap), cornerRadius = corner)
                label(name, r.center.x, r.center.y, min(r.height * 0.3f, r.width * 0.14f), if (on) Color.Black else Color.White)
            }
        }
    }
}
