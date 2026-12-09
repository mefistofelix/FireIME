package com.fireime.client.modes

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.view.Surface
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import com.fireime.client.Conn
import com.fireime.client.Haptics
import com.fireime.client.Prefs
import com.fireime.protocol.Msg
import com.fireime.protocol.Pad
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class GamepadActivity : ModeActivity(), SensorEventListener {
    override val mode = "pad"
    override val variants = listOf(
        Variant("classic", "Classico", "Due stick, croce e 4 tasti (stile Xbox)"),
        Variant("racing", "Guida", "Sterzi inclinando il telefono o col pollice, pedali grandi"),
        Variant("arcade", "Arcade / Retro", "Croce grande e 6 tasti: platform, picchiaduro, emulatori"),
    )
    private val pad = PadController()
    private var sensors: SensorManager? = null
    private var sensorOn = false
    private var resumed = false

    override fun onVariantChanged(v: String) {
        pad.setVariant(v)
        updateSensor()
    }

    override fun releaseAll() = pad.reset()

    override fun onResume() {
        super.onResume()
        resumed = true
        updateSensor()
    }

    override fun onPause() {
        resumed = false
        updateSensor()
        super.onPause()
    }

    /** The tilt sensor runs only while the racing layout with tilt steering is on screen. */
    private fun updateSensor() {
        val sm = sensors ?: (getSystemService(Context.SENSOR_SERVICE) as SensorManager).also { sensors = it }
        val want = resumed && pad.variant == "racing" && Prefs.padTilt
        if (want && !sensorOn) {
            val s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (s != null) sensorOn = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        } else if (!want && sensorOn) {
            sm.unregisterListener(this)
            sensorOn = false
            pad.tiltLost()
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val rot = if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: 0
        else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
        // Gravity in screen coordinates (x right, y up).
        val (x, y) = when (rot) {
            Surface.ROTATION_90 -> -e.values[1] to e.values[0]
            Surface.ROTATION_180 -> -e.values[0] to -e.values[1]
            Surface.ROTATION_270 -> e.values[1] to -e.values[0]
            else -> e.values[0] to e.values[1]
        }
        pad.tilt(x, y)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    @Composable
    override fun MenuExtras() {
        MenuHeader("Joypad")
        when (variant) {
            "racing" -> {
                MenuSwitch("Sterza inclinando il telefono", Prefs.padTilt) { Prefs.padTilt = it; pad.relayout(); updateSensor() }
                MenuSlider("Inclinazione per sterzata piena (°)", Prefs.padTiltAngle, 10f..60f) { Prefs.padTiltAngle = it }
                MenuSwitch("Inverti sterzo", Prefs.padTiltInvert) { Prefs.padTiltInvert = it }
                MenuSwitch("Pedali su A/B (invece di R2/L2)", Prefs.padPedalsAB) { Prefs.padPedalsAB = it; pad.relayout() }
                MenuSwitch("Sterzo anche sulla croce (giochi retro)", Prefs.padSteerDpad) { Prefs.padSteerDpad = it }
            }
            "arcade" -> MenuSwitch("Croce anche come stick sinistro", Prefs.padDpadStick) { Prefs.padDpadStick = it }
        }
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

/** Touch layouts + state of the virtual gamepad: classic (two sticks), racing, arcade. */
class PadController {
    var onRedraw: () -> Unit = {}
    var variant = "classic"
        private set

    private enum class Kind { STICK_L, STICK_R, STEER, DPAD, CLUSTER, BTN, PEDAL }

    /** A control with a rectangle: round (face buttons) or pill. trigger 1 = L2, 2 = R2. */
    private class Btn(val label: String, val flag: Int, val color: Color? = null, val trigger: Int = 0, val round: Boolean = false) {
        var rect = Rect.Zero
        val c get() = rect.center
        val r get() = min(rect.width, rect.height) / 2f
        fun at(c: Offset, r: Float) = apply { rect = Rect(c.x - r, c.y - r, c.x + r, c.y + r) }
        fun pill(c: Offset, r: Float) = apply { rect = Rect(c.x - r * 1.7f, c.y - r * 0.75f, c.x + r * 1.7f, c.y + r * 0.75f) }
    }

    private class Ptr(val kind: Kind, var center: Offset, var pos: Offset, var bits: Int = 0, val btn: Btn? = null, var value: Float = 1f)

    private val ptrs = HashMap<Long, Ptr>()
    private var w = 1f
    private var h = 1f

    // Current layout (unused parts stay empty).
    private var stickR = 1f
    private var lHome = Offset.Zero
    private var rHome = Offset.Zero
    private var lZone = Rect.Zero
    private var rZone = Rect.Zero
    private var steerZone = Rect.Zero
    private var dpadC = Offset.Zero
    private var dpadR = 0f
    private var dpadZone = Rect.Zero
    private var cluster: List<Btn> = emptyList()
    private var clusterBounds = Rect.Zero
    private var buttons: List<Btn> = emptyList()
    private var pedals: List<Btn> = emptyList()
    private var wheelC = Offset.Zero
    private var wheelR = 0f
    private var recenter: Btn? = null

    // Tilt steering
    private var tiltDeg = 0f
    private var tiltZero = 0f
    private var tiltActive = false

    private var lastSent: Msg.Gamepad? = null
    private var lastButtons = 0

    private val green = Color(0xFF5DBB4C)
    private val red = Color(0xFFE0453A)
    private val blue = Color(0xFF3A8FE0)
    private val yellow = Color(0xFFF2C230)

    fun setVariant(v: String) {
        variant = v
        ptrs.clear()
        relayout()
    }

    fun layout(width: Float, height: Float) {
        w = width; h = height
        relayout()
    }

    fun relayout() {
        cluster = emptyList(); buttons = emptyList(); pedals = emptyList(); recenter = null
        dpadR = 0f; wheelR = 0f
        lZone = Rect.Zero; rZone = Rect.Zero; steerZone = Rect.Zero; dpadZone = Rect.Zero; clusterBounds = Rect.Zero
        when (variant) {
            "racing" -> layoutRacing()
            "arcade" -> layoutArcade()
            else -> layoutClassic()
        }
        if (cluster.isNotEmpty()) {
            val pad = cluster.first().r * 0.5f
            clusterBounds = Rect(
                cluster.minOf { it.rect.left } - pad, cluster.minOf { it.rect.top } - pad,
                cluster.maxOf { it.rect.right } + pad, cluster.maxOf { it.rect.bottom } + pad,
            )
        }
        onRedraw()
    }

    private fun layoutClassic() {
        stickR = h * 0.17f
        lHome = Offset(w * 0.16f, h * 0.52f)
        rHome = Offset(w * 0.66f, h * 0.76f)
        lZone = Rect(0f, 0f, w * 0.5f, h)
        rZone = Rect(w * 0.5f, 0f, w, h)
        dpadC = Offset(w * 0.34f, h * 0.76f)
        dpadR = h * 0.15f
        dpadZone = Rect(dpadC.x - dpadR * 1.35f, dpadC.y - dpadR * 1.35f, dpadC.x + dpadR * 1.35f, dpadC.y + dpadR * 1.35f)
        val fc = Offset(w * 0.84f, h * 0.50f)
        val g = h * 0.14f
        val br = h * 0.08f
        cluster = listOf(
            Btn("A", Pad.A, green, round = true).at(fc + Offset(0f, g), br),
            Btn("B", Pad.B, red, round = true).at(fc + Offset(g, 0f), br),
            Btn("X", Pad.X, blue, round = true).at(fc + Offset(-g, 0f), br),
            Btn("Y", Pad.Y, yellow, round = true).at(fc + Offset(0f, -g), br),
        )
        val sh = h * 0.16f
        val sr = h * 0.05f
        buttons = listOf(
            Btn("L2", 0, trigger = 1).apply { rect = Rect(w * 0.01f, h * 0.02f, w * 0.13f, sh) },
            Btn("L1", Pad.L1).apply { rect = Rect(w * 0.14f, h * 0.02f, w * 0.31f, sh) },
            Btn("R1", Pad.R1).apply { rect = Rect(w * 0.69f, h * 0.02f, w * 0.86f, sh) },
            Btn("R2", 0, trigger = 2).apply { rect = Rect(w * 0.87f, h * 0.02f, w * 0.99f, sh) },
            Btn("SELECT", Pad.SELECT).pill(Offset(w * 0.42f, h * 0.36f), sr),
            Btn("HOME", Pad.HOME, round = true).at(Offset(w * 0.50f, h * 0.36f), sr * 1.15f),
            Btn("START", Pad.START).pill(Offset(w * 0.58f, h * 0.36f), sr),
            Btn("L3", Pad.L3).pill(Offset(w * 0.455f, h * 0.92f), sr),
            Btn("R3", Pad.R3).pill(Offset(w * 0.545f, h * 0.92f), sr),
        )
    }

    private fun layoutRacing() {
        val ab = Prefs.padPedalsAB
        val gas = Btn(if (ab) "GAS · A" else "GAS", if (ab) Pad.A else 0, trigger = if (ab) 0 else 2)
        val brake = Btn(if (ab) "FRENO · B" else "FRENO", if (ab) Pad.B else 0, trigger = if (ab) 0 else 1)
        // Everything else lives in one strip at the top, out of the way of the thumbs.
        val strip = if (ab) listOf(
            Btn("L1", Pad.L1), Btn("L2", 0, trigger = 1), Btn("X", Pad.X, blue), Btn("Y", Pad.Y, yellow),
            Btn("SELECT", Pad.SELECT), Btn("START", Pad.START), Btn("R2", 0, trigger = 2), Btn("R1", Pad.R1),
        ) else listOf(
            Btn("L1", Pad.L1), Btn("Y", Pad.Y, yellow), Btn("X", Pad.X, blue), Btn("SELECT", Pad.SELECT),
            Btn("START", Pad.START), Btn("B", Pad.B, red), Btn("A", Pad.A, green), Btn("R1", Pad.R1),
        )
        val sx = w * 0.01f
        val sw = (w * 0.98f) / strip.size
        strip.forEachIndexed { i, b -> b.rect = Rect(sx + i * sw + w * 0.004f, h * 0.02f, sx + (i + 1) * sw - w * 0.004f, h * 0.17f) }
        val top = h * 0.21f
        if (Prefs.padTilt) {
            brake.rect = Rect(w * 0.01f, top, w * 0.27f, h * 0.98f)
            gas.rect = Rect(w * 0.73f, top, w * 0.99f, h * 0.98f)
            wheelR = h * 0.24f
            wheelC = Offset(w * 0.5f, top + (h * 0.80f - top) / 2f + h * 0.02f)
            recenter = Btn("⟲ Centra sterzo", 0).apply { rect = Rect(w * 0.37f, h * 0.84f, w * 0.63f, h * 0.97f) }
        } else {
            steerZone = Rect(0f, top, w * 0.48f, h)
            stickR = w * 0.13f
            wheelR = h * 0.22f
            wheelC = Offset(w * 0.24f, top + (h - top) / 2f)
            brake.rect = Rect(w * 0.51f, h * 0.42f, w * 0.70f, h * 0.98f)
            gas.rect = Rect(w * 0.72f, top, w * 0.99f, h * 0.98f)
        }
        pedals = listOf(brake, gas)
        buttons = strip + listOfNotNull(recenter)
    }

    private fun layoutArcade() {
        dpadR = h * 0.26f
        dpadC = Offset(w * 0.21f, h * 0.60f)
        // The whole left side steers the d-pad: no need to aim for the cross.
        dpadZone = Rect(0f, h * 0.20f, w * 0.44f, h)
        val r = h * 0.105f
        val sp = min(w * 0.13f, r * 3.0f)
        val x0 = w * 0.92f - sp * 2
        cluster = listOf(
            Btn("X", Pad.X, blue, round = true).at(Offset(x0 + sp * 0.15f, h * 0.43f), r),
            Btn("Y", Pad.Y, yellow, round = true).at(Offset(x0 + sp * 1.15f, h * 0.43f), r),
            Btn("L1", Pad.L1, Color(0xFF9A6AE0), round = true).at(Offset(x0 + sp * 2.15f, h * 0.43f), r),
            Btn("A", Pad.A, green, round = true).at(Offset(x0 - sp * 0.15f, h * 0.76f), r),
            Btn("B", Pad.B, red, round = true).at(Offset(x0 + sp * 0.85f, h * 0.76f), r),
            Btn("R1", Pad.R1, Color(0xFFE07AB0), round = true).at(Offset(x0 + sp * 1.85f, h * 0.76f), r),
        )
        val sr = h * 0.055f
        buttons = listOf(
            Btn("L2", 0, trigger = 1).apply { rect = Rect(w * 0.01f, h * 0.02f, w * 0.18f, h * 0.15f) },
            Btn("SELECT", Pad.SELECT).pill(Offset(w * 0.40f, h * 0.085f), sr),
            Btn("HOME", Pad.HOME, round = true).at(Offset(w * 0.50f, h * 0.085f), sr * 1.1f),
            Btn("START", Pad.START).pill(Offset(w * 0.60f, h * 0.085f), sr),
            Btn("R2", 0, trigger = 2).apply { rect = Rect(w * 0.82f, h * 0.02f, w * 0.99f, h * 0.15f) },
        )
    }

    // ------------------------------------------------------------------ input

    private fun dist(a: Offset, b: Offset) = hypot(a.x - b.x, a.y - b.y)

    private fun clusterAt(p: Offset): Int {
        var bits = 0
        for (b in cluster) if (dist(p, b.c) < b.r * 1.45f) bits = bits or b.flag
        if (bits == 0) bits = cluster.minBy { dist(p, it.c) }.flag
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

    /** Analog pedals: the upper part gives full throttle, lower down it eases off. */
    private fun pedalValue(b: Btn, p: Offset): Float =
        if (b.trigger == 0) 1f else ((b.rect.bottom - p.y) / (b.rect.height * 0.45f)).coerceIn(0.3f, 1f)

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
                Kind.CLUSTER -> existing.bits = clusterAt(p)
                Kind.DPAD -> existing.bits = dpadAt(p)
                Kind.STICK_L, Kind.STICK_R -> {
                    // Let the base follow the thumb when it goes past the edge.
                    val d = p - existing.center
                    val len = hypot(d.x, d.y)
                    if (len > stickR) existing.center = p - d * (stickR / len)
                }
                Kind.STEER -> {
                    val dx = p.x - existing.center.x
                    if (abs(dx) > stickR) existing.center = Offset(p.x - stickR * if (dx > 0) 1f else -1f, existing.center.y)
                }
                Kind.PEDAL -> existing.value = pedalValue(existing.btn!!, p)
                Kind.BTN -> {}
            }
        }
        update()
    }

    private fun hit(p: Offset): Ptr {
        recenter?.let {
            if (it.rect.contains(p)) { tiltZero = tiltDeg; Haptics.tick(); return Ptr(Kind.BTN, p, p, 0, it) }
        }
        val slop = h * 0.015f
        for (b in buttons) if (b.rect.inflate(slop).contains(p)) return Ptr(Kind.BTN, p, p, b.flag, b)
        for (b in pedals) if (b.rect.contains(p)) return Ptr(Kind.PEDAL, p, p, b.flag, b, pedalValue(b, p))
        if (cluster.isNotEmpty() && clusterBounds.contains(p)) return Ptr(Kind.CLUSTER, p, p, clusterAt(p))
        if (dpadR > 0 && dpadZone.contains(p)) return Ptr(Kind.DPAD, p, p, dpadAt(p))
        if (steerZone.contains(p)) return Ptr(Kind.STEER, p, p)
        if (lZone.contains(p)) return Ptr(Kind.STICK_L, p, p)
        if (rZone.contains(p)) return Ptr(Kind.STICK_R, p, p)
        return Ptr(Kind.BTN, p, p)
    }

    private fun axis(ptr: Ptr?): Pair<Int, Int> {
        if (ptr == null) return 0 to 0
        val d = ptr.pos - ptr.center
        val len = hypot(d.x, d.y)
        val k = if (len > stickR) stickR / len else 1f
        return (d.x * k / stickR * 32767).roundToInt() to (d.y * k / stickR * 32767).roundToInt()
    }

    /** Gravity in screen coordinates (x right, y up), from the gravity sensor. */
    fun tilt(x: Float, y: Float) {
        val deg = Math.toDegrees(atan2(-x.toDouble(), y.toDouble())).toFloat() // + = turned clockwise
        tiltDeg = if (tiltActive) tiltDeg * 0.4f + deg * 0.6f else deg
        tiltActive = true
        update()
    }

    fun tiltLost() { tiltActive = false; update() }

    private fun tiltAxis(): Int {
        var v = (tiltDeg - tiltZero) / Prefs.padTiltAngle
        if (Prefs.padTiltInvert) v = -v
        if (abs(v) < 0.03f) v = 0f
        val i = (v.coerceIn(-1f, 1f) * 32767).roundToInt()
        return i / 128 * 128 // fewer packets for tiny hand tremors
    }

    private fun update() {
        var buttons = 0
        var lt = 0f
        var rt = 0f
        var lx = 0; var ly = 0; var rx = 0; var ry = 0
        for (ptr in ptrs.values) {
            when (ptr.kind) {
                Kind.STICK_L -> axis(ptr).let { lx = it.first; ly = it.second }
                Kind.STICK_R -> axis(ptr).let { rx = it.first; ry = it.second }
                Kind.STEER -> lx = ((ptr.pos.x - ptr.center.x) / stickR).coerceIn(-1f, 1f).let { (it * 32767).roundToInt() }
                Kind.BTN, Kind.PEDAL -> {
                    val b = ptr.btn ?: continue
                    val v = if (ptr.kind == Kind.PEDAL) ptr.value else 1f
                    when (b.trigger) { 1 -> lt = maxOf(lt, v); 2 -> rt = maxOf(rt, v); else -> buttons = buttons or b.flag }
                }
                Kind.DPAD, Kind.CLUSTER -> buttons = buttons or ptr.bits
            }
        }
        if (variant == "racing") {
            if (Prefs.padTilt && tiltActive) lx = tiltAxis()
            if (Prefs.padSteerDpad) {
                if (lx < -13000) buttons = buttons or Pad.LEFT
                if (lx > 13000) buttons = buttons or Pad.RIGHT
            }
        }
        if (variant == "arcade" && Prefs.padDpadStick) {
            if (buttons and Pad.LEFT != 0) lx = -32767
            if (buttons and Pad.RIGHT != 0) lx = 32767
            if (buttons and Pad.UP != 0) ly = -32767
            if (buttons and Pad.DOWN != 0) ly = 32767
        }
        val ltI = (lt * Pad.TRIGGER_MAX).roundToInt()
        val rtI = (rt * Pad.TRIGGER_MAX).roundToInt()
        val triggersAsBits = (if (ltI > 0) 1 shl 20 else 0) or (if (rtI > 0) 1 shl 21 else 0)
        val pressedNow = buttons or triggersAsBits
        if (pressedNow and lastButtons.inv() != 0) Haptics.tick()
        lastButtons = pressedNow
        val msg = Msg.Gamepad(buttons, lx, ly, rx, ry, ltI, rtI)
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
        if (lZone != Rect.Zero) {
            drawStick(ptrs.values.firstOrNull { it.kind == Kind.STICK_L }, lHome, "L")
            drawStick(ptrs.values.firstOrNull { it.kind == Kind.STICK_R }, rHome, "R")
        }
        if (steerZone != Rect.Zero) {
            drawRoundRect(Color(0xFF16161E), topLeft = steerZone.topLeft + Offset(h * 0.01f, h * 0.01f),
                size = Size(steerZone.width - h * 0.02f, steerZone.height - h * 0.02f), cornerRadius = CornerRadius(h * 0.05f))
            if (ptrs.values.none { it.kind == Kind.STEER }) {
                label("◀  trascina per sterzare  ▶", steerZone.center.x, steerZone.bottom - h * 0.07f, h * 0.045f, TextDim)
            }
        }
        if (wheelR > 0) drawWheel(sent.lx / 32767f)
        if (variant == "racing" && Prefs.padTilt) {
            val msg = if (tiltActive) "Inclina il telefono per sterzare" else "Sensore di inclinazione non disponibile"
            label(msg, wheelC.x, wheelC.y + wheelR * 1.32f, h * 0.04f, TextDim)
        }
        if (dpadR > 0) drawDpad(pressed)
        if (cluster.isNotEmpty() && variant == "classic") {
            drawCircle(Panel, clusterBounds.width * 0.5f, clusterBounds.center)
        }
        for (b in cluster) drawRound(b, pressed and b.flag != 0)
        for (b in buttons) {
            val on = when {
                b === recenter -> ptrs.values.any { it.btn === b }
                b.trigger == 1 -> sent.lt > 0
                b.trigger == 2 -> sent.rt > 0
                else -> pressed and b.flag != 0
            }
            if (b.round) drawHome(b, on) else drawPill(b, on)
        }
        for (b in pedals) drawPedal(b, ptrs.values.firstOrNull { it.btn === b })
    }

    private fun DrawScope.drawRound(b: Btn, on: Boolean) {
        val col = b.color ?: Color.Gray
        drawCircle(if (on) col else Color(0xFF15151C), b.r, b.c)
        drawCircle(col.copy(alpha = if (on) 1f else 0.85f), b.r, b.c, style = Stroke(b.r * 0.1f))
        label(b.label, b.c.x, b.c.y, b.r * (if (b.label.length > 1) 0.6f else 0.85f), if (on) Color.Black else col)
    }

    private fun DrawScope.drawHome(b: Btn, on: Boolean) {
        drawCircle(if (on) Accent else PanelHi, b.r, b.c)
        label("⌂", b.c.x, b.c.y, b.r * 0.95f, if (on) Color.Black else Color.White)
    }

    private fun DrawScope.drawPill(b: Btn, on: Boolean) {
        val r = b.rect
        val corner = CornerRadius(min(r.height, r.width) * 0.45f)
        drawRoundRect(if (on) (b.color ?: Accent) else PanelHi, topLeft = r.topLeft, size = r.size, cornerRadius = corner)
        if (!on) drawRoundRect(b.color?.copy(alpha = 0.7f) ?: Color(0x22FFFFFF), topLeft = r.topLeft, size = r.size,
            cornerRadius = corner, style = Stroke(h * 0.004f))
        val size = min(r.height * 0.36f, r.width / (b.label.length * 0.62f + 0.5f))
        label(b.label, r.center.x, r.center.y, size, if (on) Color.Black else (b.color ?: Color.White))
    }

    private fun DrawScope.drawPedal(b: Btn, ptr: Ptr?) {
        val r = b.rect
        val corner = CornerRadius(r.width * 0.12f)
        drawRoundRect(PanelHi, topLeft = r.topLeft, size = r.size, cornerRadius = corner)
        val isGas = b.trigger == 2 || b.flag == Pad.A
        val col = if (isGas) Good else Bad
        if (ptr != null) {
            val fillH = r.height * ptr.value
            drawRoundRect(col.copy(alpha = 0.55f), topLeft = Offset(r.left, r.bottom - fillH), size = Size(r.width, fillH), cornerRadius = corner)
        }
        drawRoundRect(col.copy(alpha = 0.8f), topLeft = r.topLeft, size = r.size, cornerRadius = corner, style = Stroke(h * 0.006f))
        // grip lines
        for (i in 0 until 4) {
            val y = r.top + r.height * (0.18f + i * 0.08f)
            drawLine(Color(0x33FFFFFF), Offset(r.left + r.width * 0.25f, y), Offset(r.right - r.width * 0.25f, y), strokeWidth = h * 0.008f, cap = StrokeCap.Round)
        }
        label(b.label, r.center.x, r.center.y + r.height * 0.12f, min(r.width * 0.16f, h * 0.07f), Color.White)
        if (b.trigger != 0) label("più in alto = più forte", r.center.x, r.bottom - h * 0.05f, min(r.width * 0.07f, h * 0.032f), TextDim)
    }

    private fun DrawScope.drawWheel(steer: Float) {
        val a = steer * 110f * (Math.PI / 180f).toFloat()
        val ring = wheelR * 0.16f
        drawCircle(Color(0xFF16161E), wheelR + ring, wheelC)
        drawCircle(PanelHi, wheelR, wheelC, style = Stroke(ring))
        fun dir(deg: Float): Offset {
            val t = a + deg * (Math.PI / 180f).toFloat()
            return Offset(sin(t), -cos(t))
        }
        for (deg in listOf(90f, -90f, 180f)) {
            drawLine(PanelHi, wheelC, wheelC + dir(deg) * wheelR, strokeWidth = ring * 0.8f, cap = StrokeCap.Round)
        }
        drawCircle(Color(0xFF3A3A4A), wheelR * 0.26f, wheelC)
        drawCircle(Accent, ring * 0.75f, wheelC + dir(0f) * wheelR)
        val pct = (steer * 100).roundToInt()
        label(if (pct == 0) "0" else if (pct > 0) "$pct ▶" else "◀ ${-pct}", wheelC.x, wheelC.y, wheelR * 0.18f,
            if (pct == 0) TextDim else Color.White)
    }

    private fun DrawScope.drawDpad(pressed: Int) {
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
