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
    override val variants = listOf(
        Variant("touchpad", "Touchpad", "Come il touchpad di un portatile"),
        Variant("air", "Air mouse", "Punta il telefono verso la TV e muovilo"),
        Variant("remote", "Telecomando", "Scorri per le frecce, tocca per OK, tasti multimediali"),
    )
    private val mouse = MouseController()
    private var sensors: SensorManager? = null
    private var sensorOn = false
    private var resumed = false

    override fun onVariantChanged(v: String) {
        mouse.setVariant(v)
        updateSensor()
    }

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

    private fun updateSensor() {
        val sm = sensors ?: (getSystemService(Context.SENSOR_SERVICE) as SensorManager).also { sensors = it }
        val want = resumed && mouse.variant == "air"
        if (want && !sensorOn) {
            // Gyroscope when present; otherwise compass + accelerometer (e.g. Galaxy A16 has no gyroscope).
            val s = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
                ?: sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            airSource = when (s?.type) {
                Sensor.TYPE_GYROSCOPE -> "giroscopio"
                null -> ""
                else -> "bussola (il telefono non ha giroscopio: meno preciso)"
            }
            s?.let { sensorOn = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        } else if (!want && sensorOn) {
            sm.unregisterListener(this)
            sensorOn = false
        }
    }

    /** Which sensor drives the air mouse ("" = none available). */
    var airSource by androidx.compose.runtime.mutableStateOf("?")
        private set

    private val rot = FloatArray(9)
    private val ori = FloatArray(3)

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) { mouse.gyro(e.values[0], e.values[1], e.values[2], e.timestamp); return }
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        SensorManager.getOrientation(rot, ori)
        mouse.orientation(ori[0], ori[1])
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun releaseAll() = mouse.reset()

    @Composable
    override fun MenuExtras() {
        MenuHeader("Mouse")
        if (variant == "air") MenuHeader("Movimento: " + airSource.ifEmpty { "nessun sensore disponibile" })
        if (variant != "remote") MenuSlider("Velocità", Prefs.mouseSpeed, 0.5f..4f) { Prefs.mouseSpeed = it }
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

/** Touchpad / air mouse / TV remote gestures → mouse, keyboard-arrow and media reports. */
class MouseController {
    var onRedraw: () -> Unit = {}
    var variant = "touchpad"
        private set

    private enum class Zone { PAD, LEFT, MIDDLE, RIGHT, SCROLL, FREEZE, NAV, MEDIA, NONE }

    private class Ptr(val zone: Zone, val start: Offset, var last: Offset, val t0: Long, var lastT: Long, var moved: Float = 0f) {
        var anchor = start
        var media = -1
        var steps = 0
        /** Touchpad: the cursor starts moving only once the finger left the tap slop. */
        var tracking = false
    }

    private class Media(val label: String, val usage: Int) { var rect = Rect.Zero }

    private val ptrs = HashMap<Long, Ptr>()
    private var w = 1f
    private var h = 1f
    private var padRect = Rect.Zero
    private var scrollRect = Rect.Zero
    private var freezeRect = Rect.Zero
    private var navRect = Rect.Zero
    private val buttonRects = LinkedHashMap<Zone, Rect>()
    private val media = listOf(
        Media("⏪", 0xB4), Media("⏩", 0xB3),
        Media("Vol −", 0xEA), Media("Vol +", 0xE9),
        Media("Muto", 0xE2), Media("⏯", 0xCD),
    )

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
    private var gyroMuteUntil = 0L
    private var lastArrow = 0
    private var lastArrowT = 0L

    private val buttons get() = held or (if (dragHeld) 1 else 0)

    fun setVariant(v: String) {
        variant = v
        ptrs.clear()
        layout(w, h)
    }

    fun layout(width: Float, height: Float) {
        w = width; h = height
        padRect = Rect.Zero; scrollRect = Rect.Zero; freezeRect = Rect.Zero; navRect = Rect.Zero
        buttonRects.clear()
        media.forEach { it.rect = Rect.Zero }
        when (variant) {
            "air" -> {
                // Left thumb: right click, freeze, scroll. Right thumb: a huge left button.
                buttonRects[Zone.RIGHT] = Rect(0f, 0f, w * 0.22f, h * 0.5f)
                freezeRect = Rect(0f, h * 0.5f, w * 0.22f, h)
                scrollRect = Rect(w * 0.22f, 0f, w * 0.34f, h)
                buttonRects[Zone.LEFT] = Rect(w * 0.34f, 0f, w, h)
            }
            "remote" -> {
                navRect = Rect(0f, 0f, w * 0.64f, h)
                val gx = w * 0.64f
                val cw = (w - gx) / 2f
                val rh = h / 3f
                media.forEachIndexed { i, m ->
                    val c = i % 2; val r = i / 2
                    m.rect = Rect(gx + c * cw, r * rh, gx + (c + 1) * cw, (r + 1) * rh)
                }
            }
            else -> {
                val barH = min(h * 0.2f, 240f).coerceAtLeast(150f)
                val stripW = min(w * 0.14f, 170f)
                padRect = Rect(0f, 0f, w - stripW, h - barH)
                scrollRect = Rect(w - stripW, 0f, w, h - barH)
                buttonRects[Zone.LEFT] = Rect(0f, h - barH, w * 0.43f, h)
                buttonRects[Zone.MIDDLE] = Rect(w * 0.43f, h - barH, w * 0.57f, h)
                buttonRects[Zone.RIGHT] = Rect(w * 0.57f, h - barH, w, h)
            }
        }
        onRedraw()
    }

    private fun zoneAt(p: Offset): Zone {
        for ((z, r) in buttonRects) if (r.contains(p)) return z
        if (scrollRect.contains(p)) return Zone.SCROLL
        if (freezeRect.contains(p)) return Zone.FREEZE
        if (navRect.contains(p)) return Zone.NAV
        if (media.any { it.rect.contains(p) }) return Zone.MEDIA
        if (padRect.contains(p)) return Zone.PAD
        return Zone.NONE
    }

    private fun send(dx: Int = 0, dy: Int = 0, wheel: Int = 0, pan: Int = 0) =
        Conn.send(Msg.Mouse(buttons, dx, dy, wheel, pan))

    private val clickHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** Finger travel (px, ~10 dp) below which a touch is a tap and does not move the cursor. */
    private val tapSlop get() = min(w, h) * 0.03f

    private fun click(mask: Int) {
        Haptics.tick()
        // Hold the button ~40 ms: a zero-length press can be dropped by the TV (e.g. while the pointer is hidden).
        Conn.send(Msg.Mouse(buttons or mask, 0, 0, 0, 0))
        clickHandler.postDelayed({ Conn.send(Msg.Mouse(buttons, 0, 0, 0, 0)) }, 40)
    }

    private fun keyTap(usage: Int) {
        Conn.send(Msg.Keyboard(0, intArrayOf(usage)))
        Conn.send(Msg.Keyboard(0, IntArray(0)))
    }

    private fun move(dx: Float, dy: Float, factor: Float) {
        accX += dx * factor; accY += dy * factor
        val ix = accX.toInt(); val iy = accY.toInt()
        if (ix != 0 || iy != 0) { accX -= ix; accY -= iy; send(dx = ix, dy = iy) }
    }

    private fun pressButton(mask: Int) {
        held = held or mask
        Haptics.tick()
        gyroMuteUntil = System.currentTimeMillis() + 90
        send()
    }

    private fun releaseButton(mask: Int) {
        held = held and mask.inv()
        gyroMuteUntil = System.currentTimeMillis() + 90
        send()
    }

    fun touch(id: Long, x: Float, y: Float, down: Boolean) {
        val p = Offset(x, y)
        val now = System.currentTimeMillis()
        val ptr = ptrs[id]
        if (down && ptr == null) {
            val z = zoneAt(p)
            val np = Ptr(z, p, p, now, now)
            ptrs[id] = np
            when (z) {
                Zone.LEFT -> pressButton(1)
                Zone.RIGHT -> pressButton(2)
                Zone.MIDDLE -> pressButton(4)
                Zone.FREEZE -> Haptics.tick()
                Zone.MEDIA -> {
                    np.media = media.indexOfFirst { it.rect.contains(p) }
                    Haptics.tick()
                    Conn.send(Msg.Consumer(media[np.media].usage))
                }
                Zone.PAD -> {
                    val padCount = ptrs.values.count { it.zone == Zone.PAD }
                    if (padCount == 1) {
                        gestureMaxFingers = 1; gestureStart = now; gestureMoved = 0f
                        if (now - lastTapTime < 260) { dragHeld = true; send() }
                    } else {
                        gestureMaxFingers = maxOf(gestureMaxFingers, padCount)
                    }
                }
                Zone.SCROLL, Zone.NAV, Zone.NONE -> {}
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
                    if (pads.size == 1 && !ptr.tracking && ptr.moved >= tapSlop) ptr.tracking = true
                    if (pads.size == 1 && ptr.tracking) {
                        val speed = hypot(d.x, d.y) / dt
                        move(d.x, d.y, Prefs.mouseSpeed * (1f + min(speed, 4f) * 0.55f))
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
                    // In touchpad mode, holding a button and moving the same finger drags.
                    if (variant == "touchpad" && abs(d.x) + abs(d.y) > 0) move(d.x, d.y, Prefs.mouseSpeed)
                }
                Zone.NAV -> {
                    // Every step of the swipe is one arrow press, like a TV remote's touch surface.
                    val step = h * 0.10f
                    val a = p - ptr.anchor
                    if (maxOf(abs(a.x), abs(a.y)) > step) {
                        val usage = if (abs(a.x) > abs(a.y)) (if (a.x > 0) HidKeys.RIGHT else HidKeys.LEFT)
                        else (if (a.y > 0) HidKeys.DOWN else HidKeys.UP)
                        keyTap(usage)
                        Haptics.tick()
                        ptr.anchor = p
                        ptr.steps++
                        lastArrow = usage; lastArrowT = now
                        onRedraw()
                    }
                }
                Zone.FREEZE, Zone.MEDIA, Zone.NONE -> {}
            }
            return
        }
        // Finger up
        ptrs.remove(id)
        when (ptr.zone) {
            Zone.LEFT -> releaseButton(1)
            Zone.RIGHT -> releaseButton(2)
            Zone.MIDDLE -> releaseButton(4)
            Zone.MEDIA -> Conn.send(Msg.Consumer(0))
            Zone.FREEZE -> { lastGyroT = 0; oriAz = Float.NaN }
            Zone.NAV -> if (ptr.steps == 0 && ptr.moved < h * 0.05f) {
                Haptics.tick()
                if (now - ptr.t0 > 600) { Conn.send(Msg.Consumer(0x40)); Conn.send(Msg.Consumer(0)) } // long press: menu
                else keyTap(HidKeys.ENTER)
                lastArrow = HidKeys.ENTER; lastArrowT = now
            }
            Zone.PAD -> if (ptrs.values.none { it.zone == Zone.PAD }) {
                // Laptop-style tap: short and still (within the slop) = click; anything else was a cursor move.
                val quick = now - gestureStart < 300 && gestureMoved < tapSlop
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
            Zone.SCROLL, Zone.NONE -> {}
        }
        onRedraw()
    }

    /** Air mouse: rotate the phone to move the cursor (rad/s → pixels). */
    fun gyro(x: Float, y: Float, z: Float, t: Long) {
        if (variant != "air" || ptrs.values.any { it.zone == Zone.FREEZE }) { lastGyroT = 0; return }
        if (lastGyroT == 0L) { lastGyroT = t; return }
        val dt = (t - lastGyroT) / 1e9f
        lastGyroT = t
        if (System.currentTimeMillis() < gyroMuteUntil) return // a click must not nudge the pointer
        val k = 900f * Prefs.mouseSpeed * dt
        move(-z, -x, k)
    }

    // Phones without gyroscope (e.g. Galaxy A16): absolute heading from compass + accelerometer.
    private var oriAz = Float.NaN
    private var oriPitch = 0f
    private var oriAnchorAz = 0f
    private var oriAnchorPitch = 0f

    private fun wrap(a: Float): Float {
        var v = a
        while (v > Math.PI) v -= (2 * Math.PI).toFloat()
        while (v < -Math.PI) v += (2 * Math.PI).toFloat()
        return v
    }

    /** Orientation fallback: azimuth/pitch in radians, smoothed, with a small dead band against compass jitter. */
    fun orientation(az: Float, pitch: Float) {
        if (variant != "air" || ptrs.values.any { it.zone == Zone.FREEZE }) { oriAz = Float.NaN; return }
        if (oriAz.isNaN()) { oriAz = az; oriPitch = pitch; oriAnchorAz = az; oriAnchorPitch = pitch; return }
        oriAz = wrap(oriAz + 0.3f * wrap(az - oriAz))
        oriPitch += 0.3f * (pitch - oriPitch)
        val dAz = wrap(oriAz - oriAnchorAz)
        val dPitch = oriPitch - oriAnchorPitch
        if (kotlin.math.hypot(dAz, dPitch) < 0.004f) return
        oriAnchorAz = oriAz; oriAnchorPitch = oriPitch
        if (System.currentTimeMillis() < gyroMuteUntil) return
        move(dAz, dPitch, 900f * Prefs.mouseSpeed)
    }

    fun reset() {
        if (ptrs.values.any { it.zone == Zone.MEDIA }) Conn.send(Msg.Consumer(0))
        ptrs.clear(); held = 0; dragHeld = false
        Conn.send(Msg.Mouse(0, 0, 0, 0, 0))
        onRedraw()
    }

    // ------------------------------------------------------------------ drawing

    fun draw(s: DrawScope) = with(s) {
        val g = min(w, h) * 0.012f
        val corner = CornerRadius(min(w, h) * 0.04f)
        if (padRect != Rect.Zero) drawPad(g, corner)
        if (navRect != Rect.Zero) drawNav(g)
        if (scrollRect != Rect.Zero) {
            val sr = Rect(scrollRect.left + g / 2, scrollRect.top + g, scrollRect.right - g, scrollRect.bottom - g / 2)
            val scrolling = ptrs.values.any { it.zone == Zone.SCROLL }
            drawRoundRect(if (scrolling) Color(0xFF3A2A1C) else PanelHi, topLeft = sr.topLeft, size = sr.size, cornerRadius = corner)
            label("▲", sr.center.x, sr.top + sr.width * 0.45f, sr.width * 0.3f, TextDim)
            label("▼", sr.center.x, sr.bottom - sr.width * 0.45f, sr.width * 0.3f, TextDim)
            for (i in 0 until 5) {
                val y = sr.center.y + (i - 2) * sr.width * 0.22f
                drawLine(Color(0x55FFFFFF), Offset(sr.left + sr.width * 0.3f, y), Offset(sr.right - sr.width * 0.3f, y), strokeWidth = 4f)
            }
        }
        if (freezeRect != Rect.Zero) {
            val on = ptrs.values.any { it.zone == Zone.FREEZE }
            val r = Rect(freezeRect.left + g, freezeRect.top + g / 2, freezeRect.right - g / 2, freezeRect.bottom - g)
            drawRoundRect(if (on) Warn else Panel, topLeft = r.topLeft, size = r.size, cornerRadius = corner)
            label("✋ Ferma", r.center.x, r.center.y - r.height * 0.08f, min(r.width * 0.16f, r.height * 0.12f), if (on) Color.Black else Color.White)
            label("tieni premuto", r.center.x, r.center.y + r.height * 0.1f, min(r.width * 0.09f, r.height * 0.07f), if (on) Color.Black else TextDim)
        }
        for ((z, rect) in buttonRects) {
            val mask = when (z) { Zone.LEFT -> 1; Zone.RIGHT -> 2; else -> 4 }
            val on = buttons and mask != 0
            val rr = Rect(rect.left + g, rect.top + g / 2, rect.right - g, rect.bottom - g)
            drawRoundRect(if (on) Accent else PanelHi, topLeft = rr.topLeft, size = rr.size, cornerRadius = corner)
            val name = when (z) { Zone.LEFT -> "Sinistro"; Zone.RIGHT -> "Destro"; else -> "●" }
            val ts = min(rr.height * if (z == Zone.MIDDLE) 0.18f else 0.22f, rr.width * 0.16f)
            label(name, rr.center.x, rr.center.y, ts, if (on) Color.Black else Color.White)
            if (variant == "air" && z == Zone.LEFT && !on) {
                label("Punta il telefono verso la TV e muovilo", rr.center.x, rr.center.y + ts * 1.6f, ts * 0.4f, TextDim)
            }
        }
        for ((i, m) in media.withIndex()) {
            if (m.rect == Rect.Zero) continue
            val on = ptrs.values.any { it.zone == Zone.MEDIA && it.media == i }
            val r = Rect(m.rect.left + g / 2, m.rect.top + g / 2, m.rect.right - g / 2, m.rect.bottom - g / 2)
            drawRoundRect(if (on) Accent else PanelHi, topLeft = r.topLeft, size = r.size, cornerRadius = corner)
            label(m.label, r.center.x, r.center.y, min(r.height * 0.3f, r.width * 0.22f), if (on) Color.Black else Color.White)
        }
    }

    private fun DrawScope.drawPad(g: Float, corner: CornerRadius) {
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
            label("Trascina per muovere · tocca per cliccare", pad.center.x, cy - ts * 0.9f, ts * 1.1f, TextDim)
            label("2 dita: scorri e click destro · doppio tocco e trascina: seleziona", pad.center.x, cy + ts * 0.9f, ts * 0.85f, Color(0xFF6A6A7A))
        }
        for (p in ptrs.values) if (p.zone == Zone.PAD) {
            drawCircle(AccentDim, h * 0.055f, p.last)
            drawCircle(Accent, h * 0.055f, p.last, style = Stroke(3f))
        }
    }

    private fun DrawScope.drawNav(g: Float) {
        val r = Rect(navRect.left + g, navRect.top + g, navRect.right - g, navRect.bottom - g)
        drawRoundRect(Panel, topLeft = r.topLeft, size = r.size, cornerRadius = CornerRadius(min(w, h) * 0.06f))
        val c = r.center
        val rad = min(r.width, r.height) * 0.36f
        // Highlight the last direction while the finger is still on the surface.
        val flash = ptrs.values.any { it.zone == Zone.NAV } && System.currentTimeMillis() - lastArrowT < 1500
        drawCircle(PanelHi, rad, c, style = Stroke(rad * 0.04f))
        val okOn = flash && lastArrow == HidKeys.ENTER
        drawCircle(if (okOn) Accent else PanelHi, rad * 0.32f, c)
        label("OK", c.x, c.y, rad * 0.2f, if (okOn) Color.Black else Color.White)
        for ((u, d, t) in listOf(
            Triple(HidKeys.UP, Offset(0f, -1f), "▲"), Triple(HidKeys.DOWN, Offset(0f, 1f), "▼"),
            Triple(HidKeys.LEFT, Offset(-1f, 0f), "◀"), Triple(HidKeys.RIGHT, Offset(1f, 0f), "▶"),
        )) {
            val on = flash && lastArrow == u
            label(t, c.x + d.x * rad * 0.7f, c.y + d.y * rad * 0.7f, rad * 0.2f, if (on) Accent else TextDim)
        }
        if (ptrs.values.none { it.zone == Zone.NAV }) {
            label("Scorri per muoverti · tocca per OK · tieni premuto per Menu", c.x, r.bottom - min(w, h) * 0.05f,
                min(w, h) * 0.03f, TextDim)
        }
    }
}
