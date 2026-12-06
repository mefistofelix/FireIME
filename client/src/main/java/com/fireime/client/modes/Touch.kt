package com.fireime.client.modes

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Raw multi-touch: every pointer change is reported (id, position, pressed) so each mode
 * can do its own hit testing and let fingers slide between controls.
 */
fun Modifier.multiTouch(onTouch: (id: Long, x: Float, y: Float, down: Boolean) -> Unit): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val ev = awaitPointerEvent()
                for (c in ev.changes) {
                    onTouch(c.id.value, c.position.x, c.position.y, c.pressed)
                    c.consume()
                }
            }
        }
    }
