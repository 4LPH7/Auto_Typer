package com.alph7.autotyper

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcModelsTest {
    private val code = "0123456789ABCDEFGHJK"

    @Test
    fun readsTheDesktopQrCode() {
        val request = PairRequest.fromQr("autotyper://pair?v=2&host=192.168.1.5&port=8765&id=ab12&code=$code")
        assertEquals(PairRequest("192.168.1.5", 8765, "ab12", code), request)
    }

    @Test
    fun ignoresOtherQrCodes() {
        assertNull(PairRequest.fromQr("https://example.com/pair?v=2&host=1.2.3.4&port=1&id=a&code=$code"))
        assertNull(PairRequest.fromQr("autotyper://pair?v=2&host=192.168.1.5&port=8765&id=a&code=SHORT"))
        assertNull(PairRequest.fromQr("autotyper://pair?host=192.168.1.5&port=8765&code=K7Q2M9XD&v=1"))
        assertNull(PairRequest.fromQr("autotyper://pair?v=2&host=192.168.1.5&port=8765&code=$code")) // no id
    }

    @Test
    fun readsATypedAddressAndCode() {
        assertEquals(
            PairRequest("192.168.1.5", 8765, null, code),
            PairRequest.fromTyped(" 192.168.1.5:8765 ", "01234-56789-abcde-fghjk"),
        )
        assertEquals(PairRequest.DEFAULT_PORT, PairRequest.fromTyped("192.168.1.5", code)?.port)
        assertNull(PairRequest.fromTyped("192.168.1.5:99999", code))
        assertNull(PairRequest.fromTyped("192.168.1.5", "K7Q2 M9XD")) // a v1 code
    }

    @Test
    fun readsTheStatusReply() {
        val status = PcStatus.fromJson(
            JSONObject(
                """{"version":1,"phase":"typing","title":"Typing","detail":"58 of 149 keystrokes",
                "done":58,"total":149,"elapsed_s":2.4,"settings":{"speed_ms":40,"delay_ms":0,
                "loop_count":2,"human_jitter_pct":10,"caps_mode":"uppercase",
                "paste_mode":true,"focus_guard":false}}""",
            ),
        )
        assertTrue(status.running)
        assertEquals(58f / 149, status.progress, 0.0001f)
        assertEquals(TypingSettings(40, 0, 2, 10, "uppercase", pasteMode = true, focusGuard = false), status.settings)
    }

    @Test
    fun sendsSettingsUnderTheProtocolNames() {
        val json = TypingSettings(speedMs = 30, jitterPct = 5, capsMode = "lowercase").toJson()
        assertEquals(30, json.getInt("speed_ms"))
        assertEquals(5, json.getInt("human_jitter_pct"))
        assertEquals("lowercase", json.getString("caps_mode"))
        assertEquals(false, json.getBoolean("paste_mode"))
        assertEquals(true, json.getBoolean("focus_guard"))
    }
}
