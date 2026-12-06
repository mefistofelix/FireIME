package com.fireime.client.modes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import com.fireime.client.Conn
import com.fireime.client.Haptics
import com.fireime.client.Prefs
import com.fireime.protocol.Msg
import com.fireime.protocol.Pad
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

class GamepadActivity : ModeActivity() {
    override val mode = "pad"
    private val pad = PadController()

    override fun releaseAll() = pad.reset()

    @Composable
    override fun MenuExtras() {
        MenuHeader("Joypad")
        MenuSwitch("Vibrazione alla pressione", Prefs.hapticKeys) { Prefs.hapticKeys = it }
        MenuSwitch("Vibrazione dai giochi (motore avanzato)", Prefs.rumble) { Prefs.rumble = it }
    }

    @Composable
    override fun Content() {
        var tick by remember { mutableIntStateOf(0) }
        pad.onRedraw = { tick++ }
        Canvas(
            Modifier.fillMaxSize()
                .onSizeChanged { pad.layout(it.width.toFloat(), it.height.toFloat()) }
                .multiTouch { id, x, y, down -> pad.touch(id, x, y, down) },
        ) {
            if (tick < 0) return@Canvas
            pad.draw(this)
        }
    }
}

/** Touch layout + state of the virtual gamepad (Xbox-style, landscape, two thumbs). */
class PadController {
    var onRedraw: () -> Unit = {}

    private enum class Kind { LSTICK, RSTICK, DPAD, FACE, BUTTON }

    private class Btn(val label: String, val flag: Int, var c: Offset, var r: Float, val color: Color, val trigger: Int = 0)

    private class Ptr(val kind: Kind, var center: Offset, var pos: Offset, var buttons: Int = 0, var btn: Btn? = null)

    private val ptrs = HashMap<Long, Ptr>()
    private var w = 1f
    private var h = 1f

    private var lHome = Offset.Zero
    private var rHome = Offset.Zero
    private var stickR = 1f
    private var dpadC = Offset.Zero
    private var dpadR = 1f
    private var faceC = Offset.Zero
    private var faceGap = 1f

    private val face = listOf(
        Btn("A", Pad.A, Offset.Zero, 1f, Color(0xFF5DBB4C)),
        Btn("B", Pad.B, Offset.Zero, 1f, Color(0xFFE0453A)),
        Btn("X", Pad.X, Offset.Zero, 1f, Color(0xFF3A8FE0)),
        Btn("Y", Pad.Y, Offset.Zero, 1f, Color(0xFFF2C230)),
    )
    private val l2 = Btn("L2", 0, Offset.Zero, 0f, Color.Gray, trigger = 1)
    private val l1 = Btn("L1", Pad.L1, Offset.Zero, 0f, Color.Gray)
    private val r1 = Btn("R1", Pad.R1, Offset.Zero, 0f, Color.Gray)
    private val r2 = Btn("R2", 0, Offset.Zero, 0f, Color.Gray, trigger = 2)
    private val shoulders = listOf(l2, l1, r1, r2)
    private val shoulderRects = HashMap<Btn, Rect>()
    private val small = listOf(
        Btn("SELECT", Pad.SELECT, Offset.Zero, 1f, Color.Gray),
        Btn("HOME", Pad.HOME, Offset.Zero, 1f, Color.Gray),
        Btn("START", Pad.START, Offset.Zero, 1f, Color.Gray),
        Btn("L3", Pad.L3, Offset.Zero, 1f, Color.Gray),
        Btn("R3", Pad.R3, Offset.Zero, 1f, Color.Gray),
    )

    private var lastSent: Msg.Gamepad? = null
    private var lastButtons = 0

    fun layout(width: Float, height: Float) {
        w = width; h = height
        stickR = h * 0.17f
        lHome = Offset(w * 0.16f, h * 0.52f)
        rHome = Offset(w * 0.66f, h * 0.76f)
        dpadC = Offset(w * 0.34f, h * 0.76f)
        dpadR = h * 0.15f
        faceC = Offset(w * 0.84f, h * 0.50f)
        faceGap = h * 0.14f
        val br = h * 0.08f
        face[0].c = faceC + Offset(0f, faceGap); face[1].c = faceC + Offset(faceGap, 0f)
        face[2].c = faceC + Offset(-faceGap, 0f); face[3].c = faceC + Offset(0f, -faceGap)
        face.forEach { it.r = br }
        val sh = h * 0.16f
        shoulderRects[l2] = Rect(w * 0.01f, h * 0.02f, w * 0.13f, sh)
        shoulderRects[l1] = Rect(w * 0.14f, h * 0.02f, w * 0.31f, sh)
        shoulderRects[r1] = Rect(w * 0.69f, h * 0.02f, w * 0.86f, sh)
        shoulderRects[r2] = Rect(w * 0.87f, h * 0.02f, w * 0.99f, sh)
        val sr = h * 0.05f
        small[0].c = Offset(w * 0.42f, h * 0.36f)
        small[1].c = Offset(w * 0.50f, h * 0.36f)
        small[2].c = Offset(w * 0.58f, h * 0.36f)
        small[3].c = Offset(w * 0.455f, h * 0.92f)
        small[4].c = Offset(w * 0.545f, h * 0.92f)
        small.forEach { it.r = sr }
        onRedraw()
    }

    private fun dist(a: Offset, b: Offset) = hypot(a.x - b.x, a.y - b.y)

    private fun faceButtonsAt(p: Offset): Int {
        var bits = 0
        for (b in face) if (dist(p, b.c) < b.r * 1.45f) bits = bits or b.flag
        if (bits == 0) bits = face.minBy { dist(p, it.c) }.flag
        return bits
    }

    private fun dpadAt(p: Offset): Int {
        val d = p - dpadC
        if (hypot(d.x, d.y) < dpadR * 0.22f) return 0
        val a = Math.toDegrees(atan2(d.y.toDouble(), d.x.toDouble())) // 0 = right, 90 = down
        val sector = (((a + 360 + 22.5) % 360) / 45).toInt()
        return when (sector) {
            0 -> Pad.RIGHT; 1 -> Pad.RIGHT or Pad.DOWN; 2 -> Pad.DOWN; 3 -> Pad.DOWN or Pad.LEFT
            4 -> Pad.LEFT; 5 -> Pad.LEFT or Pad.UP; 6 -> Pad.UP; else -> Pad.UP or Pad.RIGHT
        }
    }

    fun touch(id: Long, x: Float, y: Float, down: Boolean) {
        val p = Offset(x, y)
        if (!down) {
            ptrs.remove(id)
            update()
            return
        }
        val existing = ptrs[id]
        if (existing == null) {
            ptrs[id] = hit(p)
        } else {
            existing.pos = p
            when (existing.kind) {
                Kind.FACE -> existing.buttons = faceButtonsAt(p)
                Kind.DPAD -> existing.buttons = dpadAt(p)
                Kind.LSTICK, Kind.RSTICK -> {
                    // Let the base follow the thumb when it goes past the edge.
                    val d = p - existing.center
                    val len = hypot(d.x, d.y)
                    if (len > stickR) existing.center = p - d * (stickR / len)
                }
                Kind.BUTTON -> {}
            }
        }
        update()
    }

    private fun hit(p: Offset): Ptr {
        for (b in shoulders) if (shoulderRects[b]?.contains(p) == true) return Ptr(Kind.BUTTON, p, p, b.flag, b)
        for (b in small) if (dist(p, b.c) < b.r * 1.5f) return Ptr(Kind.BUTTON, p, p, b.flag, b)
        if (dist(p, faceC) < faceGap * 2.1f) return Ptr(Kind.FACE, p, p, faceButtonsAt(p))
        if (dist(p, dpadC) < dpadR * 1.35f) return Ptr(Kind.DPAD, p, p, dpadAt(p))
        return if (p.x < w * 0.5f) Ptr(Kind.LSTICK, p, p) else Ptr(Kind.RSTICK, p, p)
    }

    private fun axis(ptr: Ptr?): Pair<Int, Int> {
        if (ptr == null) return 0 to 0
        val d = ptr.pos - ptr.center
        val len = hypot(d.x, d.y)
        val k = if (len > stickR) stickR / len else 1f
        val nx = d.x * k / stickR
        val ny = d.y * k / stickR
        return (nx * 32767).roundToInt() to (ny * 32767).roundToInt()
    }

    private fun update() {
        var buttons = 0
        var lt = 0
        var rt = 0
        var lStick: Ptr? = null
        var rStick: Ptr? = null
        for (ptr in ptrs.values) {
            when (ptr.kind) {
                Kind.LSTICK -> lStick = ptr
                Kind.RSTICK -> rStick = ptr
                Kind.BUTTON -> {
                    val b = ptr.btn!!
                    when (b.trigger) { 1 -> lt = Pad.TRIGGER_MAX; 2 -> rt = Pad.TRIGGER_MAX; else -> buttons = buttons or b.flag }
                }
                else -> buttons = buttons or ptr.buttons
            }
        }
        val (lx, ly) = axis(lStick)
        val (rx, ry) = axis(rStick)
        val triggersAsBits = (if (lt > 0) 1 shl 20 else 0) or (if (rt > 0) 1 shl 21 else 0)
        val pressedNow = buttons or triggersAsBits
        if (pressedNow and lastButtons.inv() != 0) Haptics.tick()
        lastButtons = pressedNow
        val msg = Msg.Gamepad(buttons, lx, ly, rx, ry, lt, rt)
        if (msg != lastSent) {
            lastSent = msg
            Conn.send(msg)
        }
        onRedraw()
    }

    fun reset() {
        ptrs.clear()
        lastButtons = 0
        lastSent = Msg.Gamepad(0, 0, 0, 0, 0, 0, 0)
        Conn.send(lastSent!!)
        onRedraw()
    }

    // ------------------------------------------------------------------ drawing

    fun draw(s: DrawScope) = with(s) {
        val sent = lastSent ?: Msg.Gamepad(0, 0, 0, 0, 0, 0, 0)
        val pressed = sent.buttons
        // Sticks
        drawStick(ptrs.values.firstOrNull { it.kind == Kind.LSTICK }, lHome, "L")
        drawStick(ptrs.values.firstOrNull { it.kind == Kind.RSTICK }, rHome, "R")
        // D-pad: a real cross, pressed arms lit
        val arm = dpadR * 0.36f
        val len = dpadR * 1.05f
        drawCircle(Panel, dpadR * 1.25f, dpadC)
        drawRoundRect(PanelHi, topLeft = dpadC - Offset(len, arm), size = Size(len * 2, arm * 2), cornerRadius = CornerRadius(arm * 0.5f))
        drawRoundRect(PanelHi, topLeft = dpadC - Offset(arm, len), size = Size(arm * 2, len * 2), cornerRadius = CornerRadius(arm * 0.5f))
        for ((flag, dir) in listOf(Pad.UP to Offset(0f, -1f), Pad.DOWN to Offset(0f, 1f), Pad.LEFT to Offset(-1f, 0f), Pad.RIGHT to Offset(1f, 0f))) {
            val c = dpadC + dir * (len - arm)
            val on = pressed and flag != 0
            if (on) drawRoundRect(Accent, topLeft = c - Offset(arm, arm), size = Size(arm * 2, arm * 2), cornerRadius = CornerRadius(arm * 0.5f))
            val arrow = when (flag) { Pad.UP -> "▲"; Pad.DOWN -> "▼"; Pad.LEFT -> "◀"; else -> "▶" }
            label(arrow, c.x, c.y, arm * 0.8f, if (on) Color.Black else TextDim)
        }
        // Face buttons
        drawCircle(Panel, faceGap + faceGap * 0.85f, faceC)
        for (b in face) {
            val on = pressed and b.flag != 0
            drawCircle(if (on) b.color else Color(0xFF15151C), b.r, b.c)
            drawCircle(b.color.copy(alpha = if (on) 1f else 0.85f), b.r, b.c, style = Stroke(b.r * 0.1f))
            label(b.label, b.c.x, b.c.y, b.r * 0.85f, if (on) Color.Black else b.color)
        }
        // Shoulders / triggers
        for (b in shoulders) {
            val r = shoulderRects[b] ?: continue
            val on = when (b.trigger) { 1 -> sent.lt > 0; 2 -> sent.rt > 0; else -> pressed and b.flag != 0 }
            val corner = CornerRadius(r.height * 0.45f)
            drawRoundRect(if (on) Accent else PanelHi, topLeft = r.topLeft, size = r.size, cornerRadius = corner)
            if (!on) drawRoundRect(Color(0x22FFFFFF), topLeft = r.topLeft, size = r.size, cornerRadius = corner, style = Stroke(h * 0.004f))
            label(b.label, r.center.x, r.center.y, r.height * 0.36f, if (on) Color.Black else Color.White)
        }
        // Small center buttons
        for (b in small) {
            val on = pressed and b.flag != 0
            if (b.flag == Pad.HOME) {
                drawCircle(if (on) Accent else PanelHi, b.r * 1.15f, b.c)
                label("⌂", b.c.x, b.c.y, b.r * 1.1f, if (on) Color.Black else Color.White)
                continue
            }
            drawRoundRect(if (on) Accent else PanelHi, topLeft = b.c - Offset(b.r * 1.7f, b.r * 0.75f),
                size = Size(b.r * 3.4f, b.r * 1.5f), cornerRadius = CornerRadius(b.r * 0.75f))
            label(b.label, b.c.x, b.c.y, b.r * 0.55f, if (on) Color.Black else TextDim)
        }
    }

    private fun DrawScope.drawStick(ptr: Ptr?, home: Offset, name: String) {
        val center = ptr?.center ?: home
        drawCircle(Panel, stickR * 1.12f, center)
        drawCircle(PanelHi, stickR * 1.12f, center, style = Stroke(h * 0.006f))
        drawCircle(Color(0x14FFFFFF), stickR * 0.5f, center)
        val knob = if (ptr == null) center else {
            val d = ptr.pos - ptr.center
            val len = hypot(d.x, d.y)
            ptr.center + if (len > stickR) d * (stickR / len) else d
        }
        drawCircle(Color(0x55000000), stickR * 0.5f, knob + Offset(0f, stickR * 0.06f))
        drawCircle(if (ptr != null) Accent else Color(0xFF3A3A4A), stickR * 0.48f, knob)
        drawCircle(if (ptr != null) Color(0xFFFFB070) else Color(0xFF4A4A5C), stickR * 0.48f, knob, style = Stroke(h * 0.006f))
        label(name, knob.x, knob.y, stickR * 0.28f, if (ptr != null) Color.Black else TextDim)
    }
}
