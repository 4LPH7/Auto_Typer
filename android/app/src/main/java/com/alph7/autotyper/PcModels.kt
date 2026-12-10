package com.alph7.autotyper

import com.alph7.autotyper.net.SecureChannel
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * What pairing with a PC needs: where it is and the one-time code on its screen. [pcId] comes from
 * the QR code; a typed pairing learns it from the PC and pins it after enrollment.
 */
data class PairRequest(val host: String, val port: Int, val pcId: String?, val code: String) {
    companion object {
        const val DEFAULT_PORT = 8765
        const val PROTOCOL_VERSION = "2" // docs/remote-protocol.md; the PC sends it as `v=`

        /** Reads the desktop's QR code: `autotyper://pair?v=2&host=…&port=…&id=…&code=…`. */
        fun fromQr(text: String): PairRequest? {
            val uri = runCatching { URI(text.trim()) }.getOrNull() ?: return null
            if (uri.scheme != "autotyper" || uri.host != "pair") return null
            val params = uri.rawQuery.orEmpty().split("&").mapNotNull { pair ->
                val parts = pair.split("=", limit = 2)
                if (parts.size == 2) parts[0] to URLDecoder.decode(parts[1], "UTF-8") else null
            }.toMap()
            if (params["v"] != PROTOCOL_VERSION) return null // a PC speaking another protocol
            val pcId = params["id"]?.takeIf { it.isNotBlank() } ?: return null
            return of(params["host"], params["port"], pcId, params["code"])
        }

        /** Reads what a person types: `192.168.1.5:8765` (port optional) and `XXXXX-XXXXX-XXXXX-XXXXX`. */
        fun fromTyped(address: String, code: String): PairRequest? {
            val trimmed = address.trim()
            return if (":" in trimmed) {
                of(trimmed.substringBeforeLast(":"), trimmed.substringAfterLast(":"), null, code)
            } else {
                of(trimmed, DEFAULT_PORT.toString(), null, code)
            }
        }

        private fun of(host: String?, port: String?, pcId: String?, code: String?): PairRequest? {
            val portNumber = port?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val canonical = SecureChannel.canonicalCode(code.orEmpty()) ?: return null
            if (host.isNullOrBlank()) return null
            return PairRequest(host.trim(), portNumber, pcId, canonical)
        }
    }
}

/** The typing options, named as in the PC's protocol (docs/remote-protocol.md). */
data class TypingSettings(
    val speedMs: Int = 25,
    val delayMs: Int = 0,
    val loopCount: Int = 1,
    val jitterPct: Int = 0,
    val capsMode: String = "as_is",
    val pasteMode: Boolean = false,
    val focusGuard: Boolean = true,
    /** Countdown before typing, 0–30 000 ms; [startDelayEnabled] false starts at once. */
    val startDelayMs: Int = 3_000,
    val startDelayEnabled: Boolean = true,
) {
    /** The same limits the PC applies: out-of-range values are pulled into range. */
    fun clamped() = copy(
        speedMs = speedMs.coerceIn(0, 10_000),
        delayMs = delayMs.coerceIn(0, 10_000),
        loopCount = loopCount.coerceIn(0, 10_000),
        jitterPct = jitterPct.coerceIn(0, 100),
        startDelayMs = startDelayMs.coerceIn(0, 30_000),
    )

    /** The delay to wait before typing, in ms: 0 when the countdown is switched off. */
    val effectiveStartDelayMs: Int get() = if (startDelayEnabled) startDelayMs.coerceIn(0, 30_000) else 0

    fun toJson(): JSONObject = JSONObject()
        .put("speed_ms", speedMs)
        .put("delay_ms", delayMs)
        .put("loop_count", loopCount)
        .put("human_jitter_pct", jitterPct)
        .put("caps_mode", capsMode)
        .put("paste_mode", pasteMode)
        .put("focus_guard", focusGuard)
        .put("start_delay_ms", startDelayMs)
        .put("start_delay_enabled", startDelayEnabled)

    companion object {
        fun fromJson(json: JSONObject) = TypingSettings(
            speedMs = json.optInt("speed_ms", 25),
            delayMs = json.optInt("delay_ms", 0),
            loopCount = json.optInt("loop_count", 1),
            jitterPct = json.optInt("human_jitter_pct", 0),
            capsMode = json.optString("caps_mode", "as_is"),
            pasteMode = json.optBoolean("paste_mode", false),
            focusGuard = json.optBoolean("focus_guard", true),
            startDelayMs = json.optInt("start_delay_ms", 3_000),
            startDelayEnabled = json.optBoolean("start_delay_enabled", true),
        )
    }
}

/** What the PC is doing, as `GET /api/status` reports it. */
data class PcStatus(
    val phase: String,
    val title: String,
    val detail: String,
    val done: Int,
    val total: Int,
    val settings: TypingSettings,
    /** The PC's master switch; false = Standby. */
    val armed: Boolean = true,
    /** The kill switch fired: only the PC can switch typing back on. */
    val killLock: Boolean = false,
) {
    val running: Boolean get() = phase in RUNNING_PHASES
    val paused: Boolean get() = phase == "paused"
    val progress: Float get() = if (total > 0) done.toFloat() / total else 0f

    companion object {
        private val RUNNING_PHASES = setOf("countdown", "typing", "paused")

        fun fromJson(json: JSONObject) = PcStatus(
            phase = json.optString("phase"),
            title = json.optString("title"),
            detail = json.optString("detail"),
            done = json.optInt("done"),
            total = json.optInt("total"),
            settings = TypingSettings.fromJson(json.optJSONObject("settings") ?: JSONObject()),
            armed = json.optBoolean("armed", true),
            killLock = json.optBoolean("kill_lock", false),
        )
    }
}

/** The PC refused a command: [code] is the protocol error code, [message] says why. */
class PcException(val code: String, message: String) : Exception(message)
