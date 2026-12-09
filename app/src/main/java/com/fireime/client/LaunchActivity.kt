package com.fireime.client

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.fireime.client.modes.GamepadActivity
import com.fireime.client.modes.KeyboardActivity
import com.fireime.client.modes.MidiActivity
import com.fireime.client.modes.MouseActivity

/**
 * Launcher entry of the single FireIME APK: on a TV it opens the receiver status screen,
 * on a phone it opens straight on the last used input screen.
 */
class LaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cls = if (App.isTv(this)) com.fireime.server.MainActivity::class.java else when (Prefs.lastMode) {
            "mouse" -> MouseActivity::class.java
            "kb" -> KeyboardActivity::class.java
            "midi" -> MidiActivity::class.java
            else -> GamepadActivity::class.java
        }
        startActivity(Intent(this, cls))
        finish()
        overridePendingTransition(0, 0)
    }
}
