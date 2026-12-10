package com.fireime.client

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.util.UUID

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        val tv = isTv(this)
        // The Wi-Fi MIDI device only makes sense on the TV: hide it from the phone's own MIDI apps.
        setComponent(this, com.fireime.server.MidiService::class.java, tv)
        if (tv) return // TV side: nothing of the controller (discovery, Bluetooth HID) must run here
        Haptics.init(this)
        Conn.init(this)
    }

    companion object {
        /** True on Fire TV / Android TV: the same APK then acts as the receiver. */
        fun isTv(ctx: Context): Boolean {
            val ui = ctx.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager
            val pm = ctx.packageManager
            return ui.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
                pm.hasSystemFeature("android.software.leanback") ||
                pm.hasSystemFeature("amazon.hardware.fire_tv")
        }

        private fun setComponent(ctx: Context, cls: Class<*>, on: Boolean) {
            val pm = ctx.packageManager
            val cn = android.content.ComponentName(ctx, cls)
            val want = if (on) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (pm.getComponentEnabledSetting(cn) != want)
                pm.setComponentEnabledSetting(cn, want, android.content.pm.PackageManager.DONT_KILL_APP)
        }
    }
}

/** Persistent client settings, including the stable identity of this phone. */
object Prefs {
    private lateinit var p: SharedPreferences

    fun init(ctx: Context) {
        p = ctx.getSharedPreferences("fireime", Context.MODE_PRIVATE)
        if (p.getString("client_id", null) == null) p.edit().putString("client_id", UUID.randomUUID().toString()).apply()
    }

    val clientId: String get() = p.getString("client_id", "")!!
    var name: String
        get() = p.getString("name", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        set(v) = p.edit().putString("name", v).apply()
    var hapticKeys: Boolean
        get() = p.getBoolean("haptic_keys", true)
        set(v) = p.edit().putBoolean("haptic_keys", v).apply()
    var rumble: Boolean
        get() = p.getBoolean("rumble", true)
        set(v) = p.edit().putBoolean("rumble", v).apply()
    var mouseSpeed: Float
        get() = p.getFloat("mouse_speed", 1.6f)
        set(v) = p.edit().putFloat("mouse_speed", v).apply()
    var lastServer: String?
        get() = p.getString("last_server", null)
        set(v) = p.edit().putString("last_server", v).apply()
    var knownServers: String
        get() = p.getString("known_servers", "[]")!!
        set(v) = p.edit().putString("known_servers", v).apply()
    var midiChannel: Int
        get() = p.getInt("midi_channel", 0)
        set(v) = p.edit().putInt("midi_channel", v).apply()
    var midiOctave: Int
        get() = p.getInt("midi_octave", 0)
        set(v) = p.edit().putInt("midi_octave", v).apply()
    var midiScale: Boolean
        get() = p.getBoolean("midi_scale", false)
        set(v) = p.edit().putBoolean("midi_scale", v).apply()
    var midiVelocity: Boolean
        get() = p.getBoolean("midi_velocity", true)
        set(v) = p.edit().putBoolean("midi_velocity", v).apply()
    var gyroMouse: Boolean
        get() = p.getBoolean("gyro_mouse", false)
        set(v) = p.edit().putBoolean("gyro_mouse", v).apply()
    /** Input screen the app opens on ("pad", "mouse", "kb", "midi"). */
    var lastMode: String
        get() = p.getString("last_mode", "pad")!!
        set(v) = p.edit().putString("last_mode", v).apply()
    /** Layout chosen inside each input screen (e.g. joypad "classic" / "racing" / "arcade"). */
    fun variant(mode: String): String? = p.getString("variant_$mode", null)
    fun setVariant(mode: String, v: String) = p.edit().putString("variant_$mode", v).apply()
    /** Racing layout: steer by tilting the phone (else with the thumb). */
    var padTilt: Boolean
        get() = p.getBoolean("pad_tilt", true)
        set(v) = p.edit().putBoolean("pad_tilt", v).apply()
    /** Degrees of tilt for full steering lock. */
    var padTiltAngle: Float
        get() = p.getFloat("pad_tilt_angle", 30f)
        set(v) = p.edit().putFloat("pad_tilt_angle", v).apply()
    var padTiltInvert: Boolean
        get() = p.getBoolean("pad_tilt_invert", false)
        set(v) = p.edit().putBoolean("pad_tilt_invert", v).apply()
    /** Racing pedals send A/B instead of the analog triggers R2/L2. */
    var padPedalsAB: Boolean
        get() = p.getBoolean("pad_pedals_ab", false)
        set(v) = p.edit().putBoolean("pad_pedals_ab", v).apply()
    /** Racing steering also presses d-pad left/right (retro games). */
    var padSteerDpad: Boolean
        get() = p.getBoolean("pad_steer_dpad", false)
        set(v) = p.edit().putBoolean("pad_steer_dpad", v).apply()
    /** Arcade d-pad also moves the left stick. */
    var padDpadStick: Boolean
        get() = p.getBoolean("pad_dpad_stick", false)
        set(v) = p.edit().putBoolean("pad_dpad_stick", v).apply()
    var midiPianoRows: Int
        get() = p.getInt("midi_piano_rows", 2)
        set(v) = p.edit().putInt("midi_piano_rows", v).apply()
    /** Wi-Fi input: native engine started over ADB (needs ADB debugging on the TV). Bluetooth works without it. */
    var adbEngine: Boolean
        get() = p.getBoolean("adb_engine", true)
        set(v) = p.edit().putBoolean("adb_engine", v).apply()
    /** Phone as Bluetooth controller (HID). On by default, together with Wi-Fi. */
    var useBt: Boolean
        get() = p.getBoolean("use_bt", true)
        set(v) = p.edit().putBoolean("use_bt", v).apply()
    /** When both Wi-Fi and Bluetooth are connected, send input over Bluetooth instead of Wi-Fi. */
    var preferBt: Boolean
        get() = p.getBoolean("prefer_bt", false)
        set(v) = p.edit().putBoolean("prefer_bt", v).apply()
    /** Bluetooth addresses of TVs that connected to us as HID host. */
    val btHosts: Set<String> get() = p.getStringSet("bt_hosts", emptySet())!!
    fun addBtHost(addr: String) {
        if (addr !in btHosts) p.edit().putStringSet("bt_hosts", btHosts + addr).apply()
    }
}

object Haptics {
    private lateinit var vibrator: Vibrator

    fun init(ctx: Context) {
        vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    /** Tiny tick on key press. */
    fun tick() {
        if (!Prefs.hapticKeys) return
        try {
            if (Build.VERSION.SDK_INT >= 29) vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            else vibrator.vibrate(VibrationEffect.createOneShot(12, 120))
        } catch (_: Exception) {}
    }

    /** Game rumble coming from the TV (magnitudes 0..100). */
    fun rumble(strong: Int, weak: Int) {
        if (!Prefs.rumble) return
        try {
            val m = maxOf(strong, weak)
            if (m <= 0) { vibrator.cancel(); return }
            val amp = (m * 255 / 100).coerceIn(1, 255)
            vibrator.vibrate(VibrationEffect.createOneShot(600, if (vibrator.hasAmplitudeControl()) amp else VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }
}
