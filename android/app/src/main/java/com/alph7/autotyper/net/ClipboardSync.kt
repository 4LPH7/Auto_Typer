package com.alph7.autotyper.net

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build

/** What the PC does with text from the phone's clipboard (docs/remote-protocol.md, `clipboard`). */
object ClipMode {
    const val CLIPBOARD = "clipboard" // onto the PC's clipboard
    const val LOAD = "load" // into Auto Typer's text box
    const val TYPE = "type" // load and start typing
}

/** The phone's current clip. [sensitive]: marked private by the app that copied it (Android 13+). */
class PhoneClip(val text: String, val sensitive: Boolean, val timestamp: Long)

/**
 * Reads the primary clip as text. Android 10+ allows this only while this app has focus, so call it
 * from a tap, a window-focus change, or the tile's trampoline activity. Android 12+ shows a
 * "pasted from" notice each time.
 */
fun readClip(context: Context): PhoneClip? {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    val text = clip.getItemAt(0).coerceToText(context)?.toString()?.takeIf { it.isNotBlank() } ?: return null
    val description = clip.description
    val sensitive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
    return PhoneClip(text, sensitive, description.timestamp)
}

/** The PC accepts at most this much UTF-8. */
const val MAX_CLIP_BYTES = 256 * 1024

fun fitsThePc(text: String) = text.toByteArray(Charsets.UTF_8).size <= MAX_CLIP_BYTES

/**
 * Opt-in auto-sync: send the clip when the user comes back to the app, at most once per copy, never
 * a sensitive clip, and only after the app was really in the background (not on every focus change).
 */
class AutoSyncGate {
    private var lastSent = -1L

    fun shouldSend(returnedFromBackground: Boolean, clip: PhoneClip?): Boolean {
        if (!returnedFromBackground || clip == null || clip.sensitive || !fitsThePc(clip.text)) return false
        if (clip.timestamp == lastSent) return false
        lastSent = clip.timestamp
        return true
    }
}
