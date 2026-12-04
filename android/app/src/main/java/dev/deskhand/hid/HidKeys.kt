package dev.deskhand.hid

/** One HID descriptor: a keyboard (report ID 1) and consumer/media controls (report ID 2). */
object HidDescriptor {
    const val KEYBOARD_REPORT_ID = 1
    const val CONSUMER_REPORT_ID = 2

    val REPORT_MAP: ByteArray = intArrayOf(
        // Keyboard
        0x05, 0x01, //   Usage Page (Generic Desktop)
        0x09, 0x06, //   Usage (Keyboard)
        0xA1, 0x01, //   Collection (Application)
        0x85, 0x01, //     Report ID (1)
        0x05, 0x07, //     Usage Page (Keyboard/Keypad)
        0x19, 0xE0, //     Usage Minimum (Left Control)
        0x29, 0xE7, //     Usage Maximum (Right GUI)
        0x15, 0x00, //     Logical Minimum (0)
        0x25, 0x01, //     Logical Maximum (1)
        0x75, 0x01, //     Report Size (1)
        0x95, 0x08, //     Report Count (8)
        0x81, 0x02, //     Input (Data, Variable, Absolute)  -- modifier bits
        0x95, 0x01, //     Report Count (1)
        0x75, 0x08, //     Report Size (8)
        0x81, 0x01, //     Input (Constant)                  -- reserved byte
        0x95, 0x05, //     Report Count (5)
        0x75, 0x01, //     Report Size (1)
        0x05, 0x08, //     Usage Page (LEDs)
        0x19, 0x01, //     Usage Minimum (Num Lock)
        0x29, 0x05, //     Usage Maximum (Kana)
        0x91, 0x02, //     Output (Data, Variable, Absolute) -- LED report from the host
        0x95, 0x01, //     Report Count (1)
        0x75, 0x03, //     Report Size (3)
        0x91, 0x01, //     Output (Constant)                 -- LED padding
        0x95, 0x06, //     Report Count (6)
        0x75, 0x08, //     Report Size (8)
        0x15, 0x00, //     Logical Minimum (0)
        0x26, 0xFF, 0x00, // Logical Maximum (255)
        0x05, 0x07, //     Usage Page (Keyboard/Keypad)
        0x19, 0x00, //     Usage Minimum (0)
        0x29, 0xFF, //     Usage Maximum (255)
        0x81, 0x00, //     Input (Data, Array)               -- up to 6 pressed keys
        0xC0, //           End Collection
        // Consumer control (media keys)
        0x05, 0x0C, //   Usage Page (Consumer)
        0x09, 0x01, //   Usage (Consumer Control)
        0xA1, 0x01, //   Collection (Application)
        0x85, 0x02, //     Report ID (2)
        0x15, 0x00, //     Logical Minimum (0)
        0x26, 0xFF, 0x03, // Logical Maximum (1023)
        0x19, 0x00, //     Usage Minimum (0)
        0x2A, 0xFF, 0x03, // Usage Maximum (1023)
        0x75, 0x10, //     Report Size (16)
        0x95, 0x01, //     Report Count (1)
        0x81, 0x00, //     Input (Data, Array, Absolute)
        0xC0, //           End Collection
    ).map { it.toByte() }.toByteArray()

    fun keyboardReport(modifiers: Int, keys: List<Int>): ByteArray {
        require(keys.size <= 6) { "at most 6 keys at once" }
        val r = ByteArray(8)
        r[0] = modifiers.toByte()
        keys.forEachIndexed { i, k -> r[2 + i] = k.toByte() }
        return r
    }

    fun consumerReport(usage: Int): ByteArray = byteArrayOf((usage and 0xFF).toByte(), ((usage shr 8) and 0xFF).toByte())
}

/** US keyboard layout: characters and combo strings to HID usage codes. */
object KeyMap {
    const val CTRL = 0x01
    const val SHIFT = 0x02
    const val ALT = 0x04
    const val GUI = 0x08

    data class Stroke(val modifiers: Int, val key: Int)

    private val NAMED = mapOf(
        "enter" to 0x28, "return" to 0x28, "esc" to 0x29, "escape" to 0x29, "backspace" to 0x2A, "tab" to 0x2B,
        "space" to 0x2C, "capslock" to 0x39, "printscreen" to 0x46, "scrolllock" to 0x47, "pause" to 0x48,
        "insert" to 0x49, "home" to 0x4A, "pageup" to 0x4B, "delete" to 0x4C, "del" to 0x4C, "end" to 0x4D,
        "pagedown" to 0x4E, "right" to 0x4F, "left" to 0x50, "down" to 0x51, "up" to 0x52,
        "minus" to 0x2D, "equal" to 0x2E, "plus" to 0x2E, "comma" to 0x36, "period" to 0x37, "slash" to 0x38,
    )

    private val MODS = mapOf(
        "ctrl" to CTRL, "control" to CTRL,
        "shift" to SHIFT,
        "alt" to ALT, "option" to ALT, "opt" to ALT,
        "cmd" to GUI, "command" to GUI, "win" to GUI, "super" to GUI, "meta" to GUI, "gui" to GUI,
    )

    private const val UNSHIFTED = "-=[]\\;'`,./"
    private const val UNSHIFTED_CODES = "2D2E2F3031333435363738"
    private const val SHIFTED = "_+{}|:\"~<>?"
    private const val DIGIT_SHIFTED = ")!@#$%^&*("

    /** One printable character (or \n, \t) to a keystroke; null if it can't be typed on a US layout. */
    fun forChar(c: Char): Stroke? {
        when {
            c in 'a'..'z' -> return Stroke(0, 0x04 + (c - 'a'))
            c in 'A'..'Z' -> return Stroke(SHIFT, 0x04 + (c - 'A'))
            c in '1'..'9' -> return Stroke(0, 0x1E + (c - '1'))
            c == '0' -> return Stroke(0, 0x27)
            c == ' ' -> return Stroke(0, 0x2C)
            c == '\n' -> return Stroke(0, 0x28)
            c == '\t' -> return Stroke(0, 0x2B)
        }
        val u = UNSHIFTED.indexOf(c)
        if (u >= 0) return Stroke(0, UNSHIFTED_CODES.substring(u * 2, u * 2 + 2).toInt(16))
        val s = SHIFTED.indexOf(c)
        if (s >= 0) return Stroke(SHIFT, UNSHIFTED_CODES.substring(s * 2, s * 2 + 2).toInt(16))
        val d = DIGIT_SHIFTED.indexOf(c)
        if (d >= 0) return Stroke(SHIFT, if (d == 0) 0x27 else 0x1E + (d - 1))
        return null
    }

    /** "cmd+shift+m", "ctrl+alt+delete", "f5", "shift+tab" → one keystroke. */
    fun parseCombo(combo: String): Stroke {
        val parts = combo.lowercase().split('+').map { it.trim() }.filter { it.isNotEmpty() }
        require(parts.isNotEmpty()) { "empty key combo" }
        var mods = 0
        var key: Int? = null
        for (p in parts) {
            val m = MODS[p]
            if (m != null) { mods = mods or m; continue }
            require(key == null) { "only one non-modifier key per combo: '$combo'" }
            key = when {
                NAMED.containsKey(p) -> NAMED[p]
                Regex("^f([1-9]|1[0-9]|2[0-4])$").matches(p) -> {
                    val n = p.substring(1).toInt()
                    if (n <= 12) 0x3A + (n - 1) else 0x68 + (n - 13)
                }
                p.length == 1 -> forChar(p[0])?.let { s -> mods = mods or s.modifiers; s.key }
                else -> null
            } ?: throw IllegalArgumentException("unknown key '$p' in '$combo'")
        }
        // A combo of only modifiers (e.g. "shift") presses just those.
        return Stroke(mods, key ?: 0)
    }

    /** Consumer-page usages for the media keys DeckAction.Media allows. */
    val MEDIA = mapOf(
        "play_pause" to 0xCD, "next" to 0xB5, "previous" to 0xB6,
        "volume_up" to 0xE9, "volume_down" to 0xEA, "mute" to 0xE2,
    )
}
