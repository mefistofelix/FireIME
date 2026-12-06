package com.fireime.client.modes

/** USB HID keyboard usages and a US-layout character map. */
object HidKeys {
    const val ENTER = 0x28; const val ESC = 0x29; const val BKSP = 0x2A; const val TAB = 0x2B; const val SPACE = 0x2C
    const val CAPS = 0x39; const val F1 = 0x3A
    const val INSERT = 0x49; const val HOME = 0x4A; const val PGUP = 0x4B; const val DEL = 0x4C; const val END = 0x4D; const val PGDN = 0x4E
    const val RIGHT = 0x4F; const val LEFT = 0x50; const val DOWN = 0x51; const val UP = 0x52

    // Modifier usages 0xE0..0xE7 map to bits 0..7.
    const val LCTRL = 0xE0; const val LSHIFT = 0xE1; const val LALT = 0xE2; const val LGUI = 0xE3
    const val RCTRL = 0xE4; const val RSHIFT = 0xE5; const val RALT = 0xE6

    fun isModifier(u: Int) = u in 0xE0..0xE7
    fun modBit(u: Int) = 1 shl (u - 0xE0)

    private const val SHIFT = 0x100

    /** Character → usage (| SHIFT flag) for typing text. */
    private val charMap: Map<Char, Int> = buildMap {
        for (c in 'a'..'z') put(c, 0x04 + (c - 'a'))
        for (c in 'A'..'Z') put(c, (0x04 + (c - 'A')) or SHIFT)
        "1234567890".forEachIndexed { i, c -> put(c, 0x1E + i) }
        "!@#$%^&*()".forEachIndexed { i, c -> put(c, (0x1E + i) or SHIFT) }
        put('\n', ENTER); put('\t', TAB); put(' ', SPACE)
        put('-', 0x2D); put('_', 0x2D or SHIFT); put('=', 0x2E); put('+', 0x2E or SHIFT)
        put('[', 0x2F); put('{', 0x2F or SHIFT); put(']', 0x30); put('}', 0x30 or SHIFT)
        put('\\', 0x31); put('|', 0x31 or SHIFT); put(';', 0x33); put(':', 0x33 or SHIFT)
        put('\'', 0x34); put('"', 0x34 or SHIFT); put('`', 0x35); put('~', 0x35 or SHIFT)
        put(',', 0x36); put('<', 0x36 or SHIFT); put('.', 0x37); put('>', 0x37 or SHIFT)
        put('/', 0x38); put('?', 0x38 or SHIFT)
        // Accented letters fall back to the base letter.
        for ((a, b) in listOf('à' to 'a', 'è' to 'e', 'é' to 'e', 'ì' to 'i', 'ò' to 'o', 'ù' to 'u')) put(a, 0x04 + (b - 'a'))
    }

    /** Returns (usage, needsShift) or null if the character can't be typed. */
    fun forChar(c: Char): Pair<Int, Boolean>? = charMap[c]?.let { (it and 0xFF) to (it and SHIFT != 0) }

    data class Key(val label: String, val usage: Int, val width: Float = 1f, val shifted: String? = null)

    private fun k(l: String, u: Int, w: Float = 1f, s: String? = null) = Key(l, u, w, s)

    val rows: List<List<Key>> = listOf(
        listOf(k("Esc", ESC)) + (1..12).map { k("F$it", F1 + it - 1) } +
            listOf(k("Ins", INSERT), k("Home", HOME), k("End", END), k("PgUp", PGUP), k("PgDn", PGDN), k("Canc", DEL)),
        listOf(k("`", 0x35, s = "~")) +
            "1234567890".mapIndexed { i, c -> k(c.toString(), 0x1E + i, s = "!@#$%^&*()"[i].toString()) } +
            listOf(k("-", 0x2D, s = "_"), k("=", 0x2E, s = "+"), k("⌫", BKSP, 2f)),
        listOf(k("Tab", TAB, 1.5f)) + "qwertyuiop".map { k(it.toString(), 0x04 + (it - 'a')) } +
            listOf(k("[", 0x2F, s = "{"), k("]", 0x30, s = "}"), k("\\", 0x31, 1.5f, "|")),
        listOf(k("Caps", CAPS, 1.75f)) + "asdfghjkl".map { k(it.toString(), 0x04 + (it - 'a')) } +
            listOf(k(";", 0x33, s = ":"), k("'", 0x34, s = "\""), k("Invio", ENTER, 2.25f)),
        listOf(k("Shift", LSHIFT, 2.25f)) + "zxcvbnm".map { k(it.toString(), 0x04 + (it - 'a')) } +
            listOf(k(",", 0x36, s = "<"), k(".", 0x37, s = ">"), k("/", 0x38, s = "?"), k("Shift", RSHIFT, 1.75f), k("▲", UP)),
        listOf(k("Ctrl", LCTRL, 1.25f), k("Win", LGUI, 1.25f), k("Alt", LALT, 1.25f), k("", SPACE, 5.75f),
            k("AltGr", RALT, 1.25f), k("Ctrl", RCTRL, 1.25f), k("◀", LEFT), k("▼", DOWN), k("▶", RIGHT)),
    )
}
