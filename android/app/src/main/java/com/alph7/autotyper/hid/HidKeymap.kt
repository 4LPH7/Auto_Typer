package com.alph7.autotyper.hid

/** One key press on a HID keyboard: modifier bits held, and a usage id (0 for a modifier-only key). */
data class HidKey(val modifiers: Int, val usage: Int)

/**
 * Maps characters and key names to USB HID keyboard codes (HID Usage Tables, Keyboard/Keypad page 0x07),
 * for a US layout. A host with another layout types different symbols for the same codes.
 */
object HidKeymap {
    const val CTRL = 0x01
    const val SHIFT = 0x02
    const val ALT = 0x04
    const val GUI = 0x08

    /** The report id used in [DESCRIPTOR]; Android sends it for us with each report. */
    const val REPORT_ID = 1

    /** An all-keys-up report. */
    val RELEASE = ByteArray(8)

    private val MODIFIER_BITS = mapOf("ctrl" to CTRL, "shift" to SHIFT, "alt" to ALT, "win" to GUI)

    private val NAMED: Map<String, Int> = buildMap {
        put("enter", 0x28)
        put("esc", 0x29)
        put("backspace", 0x2A)
        put("tab", 0x2B)
        put("space", 0x2C)
        put("home", 0x4A)
        put("pageup", 0x4B)
        put("delete", 0x4C)
        put("end", 0x4D)
        put("pagedown", 0x4E)
        put("right", 0x4F)
        put("left", 0x50)
        put("down", 0x51)
        put("up", 0x52)
        for (number in 1..12) put("f$number", 0x3A + number - 1)
    }

    private const val LETTERS = "abcdefghijklmnopqrstuvwxyz" // usage 0x04..0x1D
    private const val DIGITS = "1234567890" // usage 0x1E..0x27
    private const val SHIFTED_DIGITS = "!@#$%^&*()"
    private const val PUNCTUATION = "-=[]\\;'`,./" // usages for the keys left of the shifted forms below
    private const val SHIFTED_PUNCTUATION = "_+{}|:\"~<>?"
    private val PUNCTUATION_USAGES = intArrayOf(0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38)

    /** The key for one character (a code point), or null when this keymap cannot type it. */
    fun forChar(codePoint: Int): HidKey? {
        if (codePoint == '\n'.code) return HidKey(0, NAMED.getValue("enter"))
        if (codePoint == '\t'.code) return HidKey(0, NAMED.getValue("tab"))
        if (codePoint == ' '.code) return HidKey(0, NAMED.getValue("space"))
        if (codePoint !in 0x21..0x7E) return null
        val char = codePoint.toChar()
        LETTERS.indexOf(char.lowercaseChar()).takeIf { it >= 0 }?.let { index ->
            return HidKey(if (char.isUpperCase()) SHIFT else 0, 0x04 + index)
        }
        DIGITS.indexOf(char).takeIf { it >= 0 }?.let { return HidKey(0, 0x1E + it) }
        SHIFTED_DIGITS.indexOf(char).takeIf { it >= 0 }?.let { return HidKey(SHIFT, 0x1E + it) }
        PUNCTUATION.indexOf(char).takeIf { it >= 0 }?.let { return HidKey(0, PUNCTUATION_USAGES[it]) }
        SHIFTED_PUNCTUATION.indexOf(char).takeIf { it >= 0 }?.let { return HidKey(SHIFT, PUNCTUATION_USAGES[it]) }
        return null
    }

    /**
     * The key for a canonical name from the tokenizer: `enter`, `f5`, `ctrl+shift+s`, `win+r`, or `win` alone.
     * Returns null for names this keymap does not know.
     */
    fun forKey(name: String): HidKey? {
        val parts = name.split("+")
        var modifiers = 0
        for (part in parts.dropLast(1)) modifiers = modifiers or (MODIFIER_BITS[part] ?: return null)
        val last = parts.last()
        MODIFIER_BITS[last]?.let { return HidKey(modifiers or it, 0) }
        NAMED[last]?.let { return HidKey(modifiers, it) }
        if (last.codePointCount(0, last.length) != 1) return null
        val character = forChar(last.codePointAt(0)) ?: return null
        return HidKey(modifiers or character.modifiers, character.usage)
    }

    /** The 8-byte boot-keyboard input report for pressing [key]: modifiers, reserved, six key slots. */
    fun press(key: HidKey): ByteArray =
        byteArrayOf(key.modifiers.toByte(), 0, key.usage.toByte(), 0, 0, 0, 0, 0)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** Keyboard report descriptor (USB HID 1.11, appendix B.1) with report id [REPORT_ID]. */
    val DESCRIPTOR: ByteArray = bytes(
        0x05, 0x01, // Usage Page (Generic Desktop)
        0x09, 0x06, // Usage (Keyboard)
        0xA1, 0x01, // Collection (Application)
        0x85, REPORT_ID, //   Report ID
        0x05, 0x07, //   Usage Page (Key Codes)
        0x19, 0xE0, //   Usage Minimum (224)
        0x29, 0xE7, //   Usage Maximum (231)
        0x15, 0x00, //   Logical Minimum (0)
        0x25, 0x01, //   Logical Maximum (1)
        0x75, 0x01, //   Report Size (1)
        0x95, 0x08, //   Report Count (8)
        0x81, 0x02, //   Input (Data, Variable, Absolute): modifier byte
        0x95, 0x01, //   Report Count (1)
        0x75, 0x08, //   Report Size (8)
        0x81, 0x01, //   Input (Constant): reserved byte
        0x95, 0x05, //   Report Count (5)
        0x75, 0x01, //   Report Size (1)
        0x05, 0x08, //   Usage Page (LEDs)
        0x19, 0x01, //   Usage Minimum (1)
        0x29, 0x05, //   Usage Maximum (5)
        0x91, 0x02, //   Output (Data, Variable, Absolute): LED report
        0x95, 0x01, //   Report Count (1)
        0x75, 0x03, //   Report Size (3)
        0x91, 0x01, //   Output (Constant): LED padding
        0x95, 0x06, //   Report Count (6)
        0x75, 0x08, //   Report Size (8)
        0x15, 0x00, //   Logical Minimum (0)
        0x25, 0x65, //   Logical Maximum (101)
        0x05, 0x07, //   Usage Page (Key Codes)
        0x19, 0x00, //   Usage Minimum (0)
        0x29, 0x65, //   Usage Maximum (101)
        0x81, 0x00, //   Input (Data, Array): six key slots
        0xC0, // End Collection
    )
}
