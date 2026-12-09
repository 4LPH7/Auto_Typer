package com.alph7.autotyper.hid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HidKeymapTest {
    private fun char(text: String) = HidKeymap.forChar(text.codePointAt(0))

    @Test
    fun mapsLettersAndShiftedLetters() {
        assertEquals(HidKey(0, 0x04), char("a"))
        assertEquals(HidKey(0, 0x1D), char("z"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x04), char("A"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x1D), char("Z"))
    }

    @Test
    fun mapsDigitsAndTheirShiftedSymbols() {
        assertEquals(HidKey(0, 0x1E), char("1"))
        assertEquals(HidKey(0, 0x27), char("0"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x1E), char("!"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x1F), char("@"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x27), char(")"))
    }

    @Test
    fun mapsPunctuationOnUsLayout() {
        assertEquals(HidKey(0, 0x2D), char("-"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x2D), char("_"))
        assertEquals(HidKey(0, 0x38), char("/"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x38), char("?"))
        assertEquals(HidKey(0, 0x31), char("\\"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x31), char("|"))
        assertEquals(HidKey(0, 0x34), char("'"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x34), char("\""))
        assertEquals(HidKey(0, 0x33), char(";"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x33), char(":"))
        assertEquals(HidKey(0, 0x35), char("`"))
        assertEquals(HidKey(HidKeymap.SHIFT, 0x35), char("~"))
    }

    @Test
    fun everyPrintableAsciiCharacterHasAKey() {
        for (code in 0x20..0x7E) assertTrue("missing ${code.toChar()}", HidKeymap.forChar(code) != null)
    }

    @Test
    fun mapsWhitespaceToKeys() {
        assertEquals(HidKey(0, 0x2C), char(" "))
        assertEquals(HidKey(0, 0x28), char("\n"))
        assertEquals(HidKey(0, 0x2B), char("\t"))
    }

    @Test
    fun cannotTypeWhatTheKeymapLacks() {
        assertNull(HidKeymap.forChar('é'.code))
        assertNull(HidKeymap.forChar("🙂".codePointAt(0)))
        assertNull(HidKeymap.forChar(0x07))
    }

    @Test
    fun mapsNamedKeys() {
        assertEquals(HidKey(0, 0x28), HidKeymap.forKey("enter"))
        assertEquals(HidKey(0, 0x3A), HidKeymap.forKey("f1"))
        assertEquals(HidKey(0, 0x45), HidKeymap.forKey("f12"))
        assertEquals(HidKey(0, 0x4C), HidKeymap.forKey("delete"))
        assertEquals(HidKey(0, 0x52), HidKeymap.forKey("up"))
        assertNull(HidKeymap.forKey("f13"))
    }

    @Test
    fun mapsCombosAndTheWindowsKey() {
        assertEquals(HidKey(HidKeymap.CTRL, 0x04), HidKeymap.forKey("ctrl+a"))
        assertEquals(HidKey(HidKeymap.CTRL or HidKeymap.SHIFT, 0x16), HidKeymap.forKey("ctrl+shift+s"))
        assertEquals(HidKey(HidKeymap.GUI, 0x15), HidKeymap.forKey("win+r"))
        assertEquals(HidKey(HidKeymap.ALT, 0x3D), HidKeymap.forKey("alt+f4"))
        assertEquals(HidKey(HidKeymap.GUI, 0), HidKeymap.forKey("win"))
        assertNull(HidKeymap.forKey("hyper+a"))
        assertNull(HidKeymap.forKey("ctrl+é"))
    }

    @Test
    fun buildsEightByteReports() {
        assertArrayEquals(
            byteArrayOf(2, 0, 4, 0, 0, 0, 0, 0),
            HidKeymap.press(HidKey(HidKeymap.SHIFT, 0x04)),
        )
        assertEquals(8, HidKeymap.RELEASE.size)
        assertTrue(HidKeymap.RELEASE.all { it == 0.toByte() })
    }

    @Test
    fun descriptorIsAKeyboardCollectionWithReportId() {
        val bytes = HidKeymap.DESCRIPTOR.map { it.toInt() and 0xFF }
        assertEquals(listOf(0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, HidKeymap.REPORT_ID), bytes.take(8))
        assertEquals(0xC0, bytes.last())
    }
}
