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
        lHome = Offset(w * 0.15f, h * 0.45f)
        rHome = Offset(w * 0.68f, h * 0.74f)
        dpadC = Offset(w * 0.32f, h * 0.74f)
        dpadR = h * 0.16f
        faceC = Offset(w * 0.85f, h * 0.45f)
        faceGap = h * 0.135f
        val br = h * 0.075f
        face[0].c = faceC + Offset(0f, faceGap); face[1].c = faceC + Offset(faceGap, 0f)
        face[2].c = faceC + Offset(-faceGap, 0f); face[3].c = faceC + Offset(0f, -faceGap)
        face.forEach { it.r = br }
        val sh = h * 0.15f
        shoulderRects[l2] = Rect(0f, 0f, w * 0.15f, sh)
        shoulderRects[l1] = Rect(w * 0.155f, 0f, w * 0.31f, sh)
        shoulderRects[r1] = Rect(w * 0.69f, 0f, w * 0.845f, sh)
        shoulderRects[r2] = Rect(w * 0.85f, 0f, w, sh)
        val sr = h * 0.05f
        small[0].c = Offset(w * 0.42f, h * 0.30f)
        small[1].c = Offset(w * 0.50f, h * 0.30f)
        small[2].c = Offset(w * 0.58f, h * 0.30f)
        small[3].c = Offset(w * 0.46f, h * 0.88f)
        small[4].c = Offset(w * 0.54f, h * 0.88f)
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
        // D-pad
        val arm = dpadR * 0.36f
        drawCircle(Panel, dpadR * 1.05f, dpadC)
        for ((flag, dir) in listOf(Pad.UP to Offset(0f, -1f), Pad.DOWN to Offset(0f, 1f), Pad.LEFT to Offset(-1f, 0f), Pad.RIGHT to Offset(1f, 0f))) {
            val c = dpadC + dir * (dpadR * 0.6f)
            val on = pressed and flag != 0
            drawRoundRect(if (on) Accent else PanelHi, topLeft = c - Offset(arm, arm), size = Size(arm * 2, arm * 2), cornerRadius = CornerRadius(arm * 0.4f))
            val arrow = when (flag) { Pad.UP -> "▲"; Pad.DOWN -> "▼"; Pad.LEFT -> "◀"; else -> "▶" }
            label(arrow, c.x, c.y, arm * 0.9f, if (on) Color.Black else TextDim)
        }
        // Face buttons
        for (b in face) {
            val on = pressed and b.flag != 0
            drawCircle(if (on) b.color else b.color.copy(alpha = 0.28f), b.r, b.c)
            drawCircle(b.color, b.r, b.c, style = Stroke(b.r * 0.08f))
            label(b.label, b.c.x, b.c.y, b.r * 0.9f, if (on) Color.Black else b.color)
        }
        // Shoulders / triggers
        for (b in shoulders) {
            val r = shoulderRects[b] ?: continue
            val on = when (b.trigger) { 1 -> sent.lt > 0; 2 -> sent.rt > 0; else -> pressed and b.flag != 0 }
            val inset = h * 0.012f
            drawRoundRect(if (on) Accent else PanelHi, topLeft = Offset(r.left + inset, r.top + inset),
                size = Size(r.width - inset * 2, r.height - inset * 2), cornerRadius = CornerRadius(h * 0.03f))
            label(b.label, r.center.x, r.center.y, r.height * 0.38f, if (on) Color.Black else Color.White)
        }
        // Small center buttons
        for (b in small) {
            val on = pressed and b.flag != 0
            drawRoundRect(if (on) Accent else PanelHi, topLeft = b.c - Offset(b.r * 1.6f, b.r * 0.8f),
                size = Size(b.r * 3.2f, b.r * 1.6f), cornerRadius = CornerRadius(b.r * 0.8f))
            label(b.label, b.c.x, b.c.y, b.r * 0.6f, if (on) Color.Black else TextDim)
        }
    }

    private fun DrawScope.drawStick(ptr: Ptr?, home: Offset, name: String) {
        val center = ptr?.center ?: home
        drawCircle(Panel, stickR * 1.08f, center)
        drawCircle(PanelHi, stickR * 1.08f, center, style = Stroke(h * 0.006f))
        val knob = if (ptr == null) center else {
            val d = ptr.pos - ptr.center
            val len = hypot(d.x, d.y)
            ptr.center + if (len > stickR) d * (stickR / len) else d
        }
        drawCircle(if (ptr != null) Accent else AccentDim, stickR * 0.46f, knob)
        label(name, knob.x, knob.y, stickR * 0.3f, Color.Black)
        if (ptr == null) label("stick $name", home.x, home.y + stickR * 1.35f, h * 0.03f, TextDim)
    }
}
