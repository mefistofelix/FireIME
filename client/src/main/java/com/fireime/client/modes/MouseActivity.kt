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

    private val buttons get() = held or (if (dragHeld) 1 else 0)

    fun layout(width: Float, height: Float) {
        w = width; h = height
        val barH = min(h * 0.2f, 220f).coerceAtLeast(140f)
        val stripW = w * 0.13f
        padRect = Rect(0f, 0f, w - stripW, h - barH)
        scrollRect = Rect(w - stripW, 0f, w, h - barH - stripW)
        gyroRect = Rect(w - stripW, h - barH - stripW, w, h - barH)
        val bw = w / 3f
        buttonRects[Zone.LEFT] = Rect(0f, h - barH, bw * 1.25f, h)
        buttonRects[Zone.MIDDLE] = Rect(bw * 1.25f, h - barH, bw * 1.75f, h)
        buttonRects[Zone.RIGHT] = Rect(bw * 1.75f, h - barH, w, h)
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
        val r = h * 0.02f
        drawRoundRect(Panel, topLeft = padRect.topLeft + Offset(r, r), size = Size(padRect.width - 2 * r, padRect.height - 2 * r), cornerRadius = CornerRadius(r * 2))
        val cy = padRect.center.y
        val ts = min(w, h) * 0.035f
        label("Trascina: muovi  ·  Tap: click", padRect.center.x, cy - ts * 1.6f, ts, TextDim)
        label("2 dita: scorri · tap a 2 dita: click destro", padRect.center.x, cy, ts, TextDim)
        label("Doppio tap e trascina: seleziona / trascina", padRect.center.x, cy + ts * 1.6f, ts, TextDim)
        for (p in ptrs.values) if (p.zone == Zone.PAD) drawCircle(AccentDim, h * 0.05f, p.last)

        drawRoundRect(PanelHi, topLeft = scrollRect.topLeft + Offset(r / 2, r), size = Size(scrollRect.width - r * 1.5f, scrollRect.height - r * 2), cornerRadius = CornerRadius(r * 2))
        for (i in 0 until 7) {
            val y = scrollRect.top + scrollRect.height * (i + 1) / 8f
            drawLine(TextDim, Offset(scrollRect.left + scrollRect.width * 0.3f, y), Offset(scrollRect.right - scrollRect.width * 0.3f, y), strokeWidth = 3f)
        }
        drawRoundRect(if (gyroOn) Accent else PanelHi, topLeft = gyroRect.topLeft + Offset(r / 2, r / 2), size = Size(gyroRect.width - r * 1.5f, gyroRect.height - r), cornerRadius = CornerRadius(r * 2))
        label("AIR", gyroRect.center.x, gyroRect.center.y, gyroRect.width * 0.22f, if (gyroOn) Color.Black else TextDim)

        for ((z, rect) in buttonRects) {
            val mask = when (z) { Zone.LEFT -> 1; Zone.RIGHT -> 2; else -> 4 }
            val on = buttons and mask != 0
            drawRoundRect(if (on) Accent else PanelHi, topLeft = rect.topLeft + Offset(r / 2, r / 2), size = Size(rect.width - r, rect.height - r), cornerRadius = CornerRadius(r * 2))
            val name = when (z) { Zone.LEFT -> "SINISTRO"; Zone.RIGHT -> "DESTRO"; else -> "•" }
            label(name, rect.center.x, rect.center.y, rect.height * 0.2f, if (on) Color.Black else Color.White)
        }
    }
}
