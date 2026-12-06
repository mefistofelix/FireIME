package com.fireime.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire protocol shared by the FireIME client (phone) and server (Fire TV).
 *
 * Every message is a small binary blob: [type:u8][payload...] in little endian.
 * Over TCP each message is prefixed by a u16 big-endian length; over BLE each
 * GATT write / notification carries exactly one message.
 */
object Proto {
    const val VERSION = 2
    /** UDP input port of the native daemon. */
    const val INPUT_PORT = 41235
    /** Discovery answered by the daemon (hid=true). */
    const val UDP_PORT = 41234
    /** Discovery answered by the TV app while the daemon is not running (hid=false). */
    const val APP_DISCOVERY_PORT = 41233
    /** Minimum daemon version this client expects; older daemons get restarted. */
    const val DAEMON_VERSION = 2

    const val DISCOVERY_QUERY = "FIREIME?"
    const val DISCOVERY_REPLY = "FIREIME!"

    const val BLE_SERVICE = "8f1d0001-6b3c-4f6e-9a3e-2f1a6b0c5e01"
    const val BLE_RX = "8f1d0002-6b3c-4f6e-9a3e-2f1a6b0c5e01" // client -> server (write)
    const val BLE_TX = "8f1d0003-6b3c-4f6e-9a3e-2f1a6b0c5e01" // server -> client (notify)
    const val BLE_CCCD = "00002902-0000-1000-8000-00805f9b34fb"
    /** Manufacturer id used in the BLE advertisement to carry the short server id. */
    const val BLE_MANUFACTURER_ID = 0xFFFF

    const val T_HELLO = 0x01
    const val T_WELCOME = 0x02
    const val T_GAMEPAD = 0x10
    const val T_KEYBOARD = 0x11
    const val T_MOUSE = 0x12
    const val T_MIDI = 0x13
    const val T_CONSUMER = 0x14
    const val T_RUMBLE = 0x20
    const val T_PING = 0x30
    const val T_PONG = 0x31
    const val T_BYE = 0x3F

    /** Feature flags announced by the server in [Msg.Welcome]. */
    const val F_HID = 1
    const val F_MIDI = 2

    const val MAX_MESSAGE = 512
}

/**
 * Datagram framing (UDP and BLE): 'F', version, seq u16 LE, session token u32 LE, message.
 * The daemon drops duplicated / reordered packets using seq; the token (from Welcome)
 * identifies the phone without any per-packet string.
 */
object Packet {
    const val HEADER = 8

    fun build(seq: Int, token: Int, msg: Msg): ByteArray {
        val m = msg.encode()
        val p = ByteArray(HEADER + m.size)
        p[0] = 'F'.code.toByte(); p[1] = Proto.VERSION.toByte()
        p[2] = seq.toByte(); p[3] = (seq shr 8).toByte()
        p[4] = token.toByte(); p[5] = (token shr 8).toByte(); p[6] = (token shr 16).toByte(); p[7] = (token shr 24).toByte()
        System.arraycopy(m, 0, p, HEADER, m.size)
        return p
    }

    fun valid(b: ByteArray, len: Int) = len > HEADER && b[0] == 'F'.code.toByte() && b[1] == Proto.VERSION.toByte()

    fun token(b: ByteArray): Int =
        (b[4].toInt() and 0xFF) or ((b[5].toInt() and 0xFF) shl 8) or ((b[6].toInt() and 0xFF) shl 16) or ((b[7].toInt() and 0xFF) shl 24)

    fun message(b: ByteArray, len: Int): Msg? = Msg.decode(b.copyOfRange(HEADER, len))
}

/** Logical gamepad buttons (bit indexes in [Msg.Gamepad.buttons]). */
object Pad {
    const val A = 1 shl 0
    const val B = 1 shl 1
    const val X = 1 shl 2
    const val Y = 1 shl 3
    const val L1 = 1 shl 4
    const val R1 = 1 shl 5
    const val SELECT = 1 shl 6
    const val START = 1 shl 7
    const val HOME = 1 shl 8
    const val L3 = 1 shl 9
    const val R3 = 1 shl 10
    const val UP = 1 shl 11
    const val DOWN = 1 shl 12
    const val LEFT = 1 shl 13
    const val RIGHT = 1 shl 14

    const val TRIGGER_MAX = 1023
}

sealed class Msg {
    data class Hello(val clientId: String, val name: String, val version: Int = Proto.VERSION) : Msg()
    data class Welcome(val serverName: String, val player: Int, val features: Int) : Msg()

    /** Sticks are -32768..32767 (y positive = down), triggers 0..1023. */
    data class Gamepad(
        val buttons: Int,
        val lx: Int, val ly: Int,
        val rx: Int, val ry: Int,
        val lt: Int, val rt: Int,
    ) : Msg()

    /** Full keyboard state: modifier bitmask and up to 6 HID usage codes. */
    class Keyboard(val modifiers: Int, val keys: IntArray) : Msg()

    /** Relative mouse report: buttons bitmask (1=L,2=R,4=M,8=back,16=fwd). */
    data class Mouse(val buttons: Int, val dx: Int, val dy: Int, val wheel: Int, val pan: Int) : Msg()

    /** Consumer control usage (0x223 home, 0x224 back, 0xCD play/pause...), 0 = release. */
    data class Consumer(val usage: Int) : Msg()

    class Midi(val data: ByteArray) : Msg()

    /** Rumble magnitudes 0..100. */
    data class Rumble(val strong: Int, val weak: Int) : Msg()
    data class Ping(val time: Long) : Msg()
    data class Pong(val time: Long) : Msg()
    object Bye : Msg()

    fun encode(): ByteArray {
        val b = ByteBuffer.allocate(Proto.MAX_MESSAGE).order(ByteOrder.LITTLE_ENDIAN)
        when (this) {
            is Hello -> { b.put(Proto.T_HELLO.toByte()); b.put(version.toByte()); putStr(b, clientId); putStr(b, name) }
            is Welcome -> { b.put(Proto.T_WELCOME.toByte()); b.put(player.toByte()); b.put(features.toByte()); putStr(b, serverName) }
            is Gamepad -> {
                b.put(Proto.T_GAMEPAD.toByte()); b.putInt(buttons)
                b.putShort(clamp16(lx)); b.putShort(clamp16(ly)); b.putShort(clamp16(rx)); b.putShort(clamp16(ry))
                b.putShort(lt.coerceIn(0, Pad.TRIGGER_MAX).toShort()); b.putShort(rt.coerceIn(0, Pad.TRIGGER_MAX).toShort())
            }
            is Keyboard -> {
                b.put(Proto.T_KEYBOARD.toByte()); b.put(modifiers.toByte())
                for (i in 0 until 6) b.put((keys.getOrNull(i) ?: 0).toByte())
            }
            is Mouse -> {
                b.put(Proto.T_MOUSE.toByte()); b.put(buttons.toByte())
                b.putShort(clamp16(dx)); b.putShort(clamp16(dy))
                b.put(wheel.coerceIn(-127, 127).toByte()); b.put(pan.coerceIn(-127, 127).toByte())
            }
            is Consumer -> { b.put(Proto.T_CONSUMER.toByte()); b.putShort(usage.toShort()) }
            is Midi -> { b.put(Proto.T_MIDI.toByte()); b.put(data.size.coerceAtMost(255).toByte()); b.put(data, 0, data.size.coerceAtMost(255)) }
            is Rumble -> { b.put(Proto.T_RUMBLE.toByte()); b.put(strong.toByte()); b.put(weak.toByte()) }
            is Ping -> { b.put(Proto.T_PING.toByte()); b.putLong(time) }
            is Pong -> { b.put(Proto.T_PONG.toByte()); b.putLong(time) }
            is Bye -> b.put(Proto.T_BYE.toByte())
        }
        return b.array().copyOf(b.position())
    }

    companion object {
        private fun clamp16(v: Int): Short = v.coerceIn(-32768, 32767).toShort()

        private fun putStr(b: ByteBuffer, s: String) {
            var bytes = s.toByteArray(Charsets.UTF_8)
            if (bytes.size > 120) bytes = bytes.copyOf(120)
            b.put(bytes.size.toByte()); b.put(bytes)
        }

        private fun getStr(b: ByteBuffer): String {
            val len = b.get().toInt() and 0xFF
            val arr = ByteArray(len); b.get(arr)
            return String(arr, Charsets.UTF_8)
        }

        /** Returns null for unknown / malformed messages. */
        fun decode(data: ByteArray, len: Int = data.size): Msg? = try {
            val b = ByteBuffer.wrap(data, 0, len).order(ByteOrder.LITTLE_ENDIAN)
            when (b.get().toInt() and 0xFF) {
                Proto.T_HELLO -> { val v = b.get().toInt() and 0xFF; Hello(getStr(b), getStr(b), v) }
                Proto.T_WELCOME -> {
                    val p = b.get().toInt() and 0xFF; val f = b.get().toInt() and 0xFF
                    Welcome(if (b.hasRemaining()) getStr(b) else "", p, f)
                }
                Proto.T_GAMEPAD -> Gamepad(
                    b.int, b.short.toInt(), b.short.toInt(), b.short.toInt(), b.short.toInt(),
                    b.short.toInt(), b.short.toInt(),
                )
                Proto.T_KEYBOARD -> { val m = b.get().toInt() and 0xFF; Keyboard(m, IntArray(6) { b.get().toInt() and 0xFF }) }
                Proto.T_MOUSE -> Mouse(b.get().toInt() and 0xFF, b.short.toInt(), b.short.toInt(), b.get().toInt(), b.get().toInt())
                Proto.T_CONSUMER -> Consumer(b.short.toInt() and 0xFFFF)
                Proto.T_MIDI -> { val n = b.get().toInt() and 0xFF; val arr = ByteArray(n); b.get(arr); Midi(arr) }
                Proto.T_RUMBLE -> Rumble(b.get().toInt() and 0xFF, b.get().toInt() and 0xFF)
                Proto.T_PING -> Ping(b.long)
                Proto.T_PONG -> Pong(b.long)
                Proto.T_BYE -> Bye
                else -> null
            }
        } catch (e: Exception) {
            null
        }

        /** TCP framing: u16 length prefix. */
        fun writeFramed(out: DataOutputStream, msg: Msg) {
            val bytes = msg.encode()
            synchronized(out) {
                out.writeShort(bytes.size)
                out.write(bytes)
                out.flush()
            }
        }

        fun readFramed(inp: DataInputStream, buf: ByteArray): Msg? {
            val len = inp.readUnsignedShort()
            if (len == 0 || len > buf.size) throw IOException("bad frame length $len")
            inp.readFully(buf, 0, len)
            return decode(buf, len)
        }
    }
}
