package com.fireime.client.modes

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

class MouseActivity : ModeActivity(), SensorEventListener {
    override val mode = "mouse"
    private val mouse = MouseController()
    private var sensors: SensorManager? = null

    override fun onResume() {
        super.onResume()
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensors?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        sensors?.unregisterListener(this)
        super.onPause()
    }

    override fun onSensorChanged(e: SensorEvent) = mouse.gyro(e.values[0], e.values[1], e.values[2], e.timestamp)
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun releaseAll() = mouse.reset()

    @Composable
    override fun MenuExtras() {
        MenuHeader("Mouse")
        MenuSlider("Velocità", Prefs.mouseSpeed, 0.5f..4f) { Prefs.mouseSpeed = it }
        MenuSwitch("Air mouse (muovi il telefono)", mouse.gyroOn) { mouse.setGyro(it) }
        MenuSwitch("Vibrazione ai click", Prefs.hapticKeys) { Prefs.hapticKeys = it }
    }

    @Composable
    override fun Content() {
        var tick by remember { mutableIntStateOf(0) }
        mouse.onRedraw = { tick++ }
        Canvas(
            Modifier.fillMaxSize()
                .onSizeChanged { mouse.layout(it.width.toFloat(), it.height.toFloat()) }
                .multiTouch { id, x, y, down -> mouse.touch(id, x, y, down) },
        ) {
            if (tick < 0) return@Canvas
            mouse.draw(this)
        }
    }
}

/** Touchpad gestures → relative mouse reports. */
class MouseController {
    var onRedraw: () -> Unit = {}

    private enum class Zone { PAD, LEFT, MIDDLE, RIGHT, SCROLL, GYRO }

    private class Ptr(val zone: Zone, val start: Offset, var last: Offset, val t0: Long, var lastT: Long, var moved: Float = 0f)

    private val ptrs = HashMap<Long, Ptr>()
    private var w = 1f
    private var h = 1f
    private var padRect = Rect.Zero
    private var scrollRect = Rect.Zero
    private var gyroRect = Rect.Zero
    private val buttonRects = HashMap<Zone, Rect>()

    private var held = 0            // buttons held via the button bar
    private var dragHeld = false    // double-tap-and-drag
    private var gestureMaxFingers = 0
    private var gestureStart = 0L
    private var gestureMoved = 0f
    private var lastTapTime = 0L
    private var accX = 0f
    private var accY = 0f
    private var scrollAcc = 0f
    private var panAcc = 0f
    private var lastGyroT = 0L
    var gyroOn = Prefs.gyroMouse
        private set

    fun setGyro(on: Boolean) { gyroOn = on; Prefs.gyroMouse = on; lastGyroT = 0; onRedraw() }

    private val buttons get() = held or (if (dragHeld) 1 else 0)

    fun layout(width: Float, height: Float) {
        w = width; h = height
        val barH = min(h * 0.2f, 240f).coerceAtLeast(150f)
        val stripW = min(w * 0.14f, 170f)
        padRect = Rect(0f, 0f, w - stripW, h - barH)
        scrollRect = Rect(w - stripW, 0f, w, h - barH)
        gyroRect = Rect.Zero
        buttonRects[Zone.LEFT] = Rect(0f, h - barH, w * 0.43f, h)
        buttonRects[Zone.MIDDLE] = Rect(w * 0.43f, h - barH, w * 0.57f, h)
        buttonRects[Zone.RIGHT] = Rect(w * 0.57f, h - barH, w, h)
        onRedraw()
    }

    private fun zoneAt(p: Offset): Zone {
        for ((z, r) in buttonRects) if (r.contains(p)) return z
        if (scrollRect.contains(p)) return Zone.SCROLL
        if (gyroRect.contains(p)) return Zone.GYRO
        return Zone.PAD
    }

    private fun send(dx: Int = 0, dy: Int = 0, wheel: Int = 0, pan: Int = 0) =
        Conn.send(Msg.Mouse(buttons, dx, dy, wheel, pan))

    private fun click(mask: Int) {
        Haptics.tick()
        Conn.send(Msg.Mouse(buttons or mask, 0, 0, 0, 0))
        Conn.send(Msg.Mouse(buttons, 0, 0, 0, 0))
    }

    fun touch(id: Long, x: Float, y: Float, down: Boolean) {
        val p = Offset(x, y)
        val now = System.currentTimeMillis()
        val ptr = ptrs[id]
        if (down && ptr == null) {
            val z = zoneAt(p)
            ptrs[id] = Ptr(z, p, p, now, now)
            when (z) {
                Zone.LEFT -> { held = held or 1; Haptics.tick(); send() }
                Zone.RIGHT -> { held = held or 2; Haptics.tick(); send() }
                Zone.MIDDLE -> { held = held or 4; Haptics.tick(); send() }
                Zone.GYRO -> { gyroOn = !gyroOn; Prefs.gyroMouse = gyroOn; Haptics.tick() }
                Zone.PAD -> {
                    val padCount = ptrs.values.count { it.zone == Zone.PAD }
                    if (padCount == 1) {
                        gestureMaxFingers = 1; gestureStart = now; gestureMoved = 0f
                        if (now - lastTapTime < 260) { dragHeld = true; send() }
                    } else {
                        gestureMaxFingers = maxOf(gestureMaxFingers, padCount)
                    }
                }
                Zone.SCROLL -> {}
            }
            onRedraw()
            return
        }
        if (ptr == null) return
        if (down) {
            val d = p - ptr.last
            val dt = (now - ptr.lastT).coerceAtLeast(1)
            ptr.moved += hypot(d.x, d.y)
            ptr.last = p; ptr.lastT = now
            when (ptr.zone) {
                Zone.PAD -> {
                    gestureMoved = maxOf(gestureMoved, ptr.moved)
                    val pads = ptrs.values.filter { it.zone == Zone.PAD }
                    if (pads.size == 1) {
                        val speed = hypot(d.x, d.y) / dt
                        val factor = Prefs.mouseSpeed * (1f + min(speed, 4f) * 0.55f)
                        accX += d.x * factor; accY += d.y * factor
                        val ix = accX.toInt(); val iy = accY.toInt()
                        if (ix != 0 || iy != 0) { accX -= ix; accY -= iy; send(dx = ix, dy = iy) }
                    } else if (pads.size >= 2 && pads.first() === ptr) {
                        // Two-finger scroll, natural direction.
                        scrollAcc += d.y; panAcc += d.x
                        val step = h * 0.035f
                        val wv = (scrollAcc / step).toInt(); val pv = (panAcc / step).toInt()
                        if (wv != 0 || pv != 0) { scrollAcc -= wv * step; panAcc -= pv * step; send(wheel = wv, pan = -pv) }
                    }
                }
                Zone.SCROLL -> {
                    scrollAcc += d.y
                    val step = h * 0.03f
                    val wv = (scrollAcc / step).toInt()
                    if (wv != 0) { scrollAcc -= wv * step; send(wheel = -wv) }
                }
                Zone.LEFT, Zone.RIGHT, Zone.MIDDLE -> {
                    // Holding a button and moving the same finger also moves the cursor (drag).
                    if (abs(d.x) + abs(d.y) > 0) {
                        accX += d.x * Prefs.mouseSpeed; accY += d.y * Prefs.mouseSpeed
                        val ix = accX.toInt(); val iy = accY.toInt()
                        if (ix != 0 || iy != 0) { accX -= ix; accY -= iy; send(dx = ix, dy = iy) }
                    }
                }
                Zone.GYRO -> {}
            }
            return
        }
        // Finger up
        ptrs.remove(id)
        when (ptr.zone) {
            Zone.LEFT -> { held = held and 1.inv(); send() }
            Zone.RIGHT -> { held = held and 2.inv(); send() }
            Zone.MIDDLE -> { held = held and 4.inv(); send() }
            Zone.PAD -> if (ptrs.values.none { it.zone == Zone.PAD }) {
                val quick = now - gestureStart < 220 && gestureMoved < h * 0.02f
                if (dragHeld) {
                    dragHeld = false
                    send()
                    if (quick) lastTapTime = 0 // completed a double click
                } else if (quick) {
                    when (gestureMaxFingers) {
                        1 -> { click(1); lastTapTime = now }
                        2 -> click(2)
                        else -> click(4)
                    }
                }
                scrollAcc = 0f; panAcc = 0f
            }
            else -> {}
        }
        onRedraw()
    }

    /** Air mouse: rotate the phone to move the cursor (rad/s → pixels). */
    fun gyro(x: Float, y: Float, z: Float, t: Long) {
        if (!gyroOn) { lastGyroT = 0; return }
        if (lastGyroT == 0L) { lastGyroT = t; return }
        val dt = (t - lastGyroT) / 1e9f
        lastGyroT = t
        val k = 900f * Prefs.mouseSpeed * dt
        accX += -z * k; accY += -x * k
        val ix = accX.toInt(); val iy = accY.toInt()
        if (ix != 0 || iy != 0) { accX -= ix; accY -= iy; send(dx = ix, dy = iy) }
    }

    fun reset() {
        ptrs.clear(); held = 0; dragHeld = false
        Conn.send(Msg.Mouse(0, 0, 0, 0, 0))
        onRedraw()
    }

    fun draw(s: DrawScope) = with(s) {
        val g = min(w, h) * 0.012f
        val corner = CornerRadius(min(w, h) * 0.04f)
        // Touchpad with a faint dot grid
        val pad = Rect(padRect.left + g, padRect.top + g, padRect.right - g / 2, padRect.bottom - g / 2)
        drawRoundRect(Panel, topLeft = pad.topLeft, size = pad.size, cornerRadius = corner)
        val step = min(w, h) * 0.09f
        var gy = pad.top + step / 2
        while (gy < pad.bottom) {
            var gx = pad.left + step / 2
            while (gx < pad.right) { drawCircle(Color(0x18FFFFFF), 2.5f, Offset(gx, gy)); gx += step }
            gy += step
        }
        if (ptrs.isEmpty()) {
            val ts = min(w, h) * 0.032f
            val cy = pad.center.y
            label(if (gyroOn) "Air mouse attivo: muovi il telefono" else "Trascina per muovere · tocca per cliccare",
                pad.center.x, cy - ts * 0.9f, ts * 1.1f, TextDim)
            label("2 dita: scorri e click destro · doppio tocco e trascina: seleziona", pad.center.x, cy + ts * 0.9f, ts * 0.85f, Color(0xFF6A6A7A))
        }
        for (p in ptrs.values) if (p.zone == Zone.PAD) {
            drawCircle(AccentDim, h * 0.055f, p.last)
            drawCircle(Accent, h * 0.055f, p.last, style = Stroke(3f))
        }

        // Scroll strip
        val sr = Rect(scrollRect.left + g / 2, scrollRect.top + g, scrollRect.right - g, scrollRect.bottom - g / 2)
        val scrolling = ptrs.values.any { it.zone == Zone.SCROLL }
        drawRoundRect(if (scrolling) Color(0xFF3A2A1C) else PanelHi, topLeft = sr.topLeft, size = sr.size, cornerRadius = corner)
        label("▲", sr.center.x, sr.top + sr.width * 0.45f, sr.width * 0.3f, TextDim)
        label("▼", sr.center.x, sr.bottom - sr.width * 0.45f, sr.width * 0.3f, TextDim)
        for (i in 0 until 5) {
            val y = sr.center.y + (i - 2) * sr.width * 0.22f
            drawLine(Color(0x55FFFFFF), Offset(sr.left + sr.width * 0.3f, y), Offset(sr.right - sr.width * 0.3f, y), strokeWidth = 4f)
        }

        // Buttons
        for ((z, rect) in buttonRects) {
            val mask = when (z) { Zone.LEFT -> 1; Zone.RIGHT -> 2; else -> 4 }
            val on = buttons and mask != 0
            val rr = Rect(rect.left + g, rect.top + g / 2, rect.right - g, rect.bottom - g)
            drawRoundRect(if (on) Accent else PanelHi, topLeft = rr.topLeft, size = rr.size, cornerRadius = corner)
            val name = when (z) { Zone.LEFT -> "Sinistro"; Zone.RIGHT -> "Destro"; else -> "●" }
            label(name, rr.center.x, rr.center.y, if (z == Zone.MIDDLE) rr.height * 0.18f else rr.height * 0.22f,
                if (on) Color.Black else Color.White)
        }
    }
}
