package com.alph7.autotyper

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.alph7.autotyper.hid.HidState
import com.alph7.autotyper.hid.HostDevice
import org.json.JSONException
import org.json.JSONObject

/** The Bluetooth keyboard screen's state: the text, options, snippets, paired devices and the run. */
class BluetoothViewModel(application: Application) : AndroidViewModel(application) {
    private val controller = (application as AutoTyperApp).controller
    private val prefs = application.getSharedPreferences("bluetooth", Context.MODE_PRIVATE)
    private val store = SnippetStore(prefs)

    var text by mutableStateOf(prefs.getString(KEY_TEXT, "").orEmpty())
        private set
    var settings by mutableStateOf(loadSettings())
        private set
    var countdownSeconds by mutableIntStateOf(prefs.getInt(KEY_COUNTDOWN, DEFAULT_COUNTDOWN_S))
        private set
    var snippets by mutableStateOf(store.load())
        private set
    var hosts by mutableStateOf<List<HostDevice>>(emptyList())
        private set
    var keyboard by mutableStateOf(controller.hid.state)
        private set
    var permissionGranted by mutableStateOf(controller.hid.hasPermission())
        private set

    val phase get() = controller.phase
    val done get() = controller.done
    val total get() = controller.total
    val countdown get() = controller.countdown
    val message get() = controller.message
    val running get() = controller.phase in ACTIVE_PHASES

    init {
        controller.hid.onStateChanged = {
            keyboard = it
            refreshHosts()
        }
        onPermissionChanged()
    }

    /** Call after the Bluetooth permission prompt, and when the screen comes back. */
    fun onPermissionChanged() {
        permissionGranted = controller.hid.hasPermission()
        if (permissionGranted) controller.hid.start()
        refreshHosts()
    }

    fun refreshHosts() {
        hosts = controller.hid.pairedHosts()
    }

    fun connect(host: HostDevice) = controller.hid.connect(host.address)

    fun disconnect() = controller.hid.disconnect()

    fun updateText(value: String) {
        text = value.take(MAX_TEXT_LENGTH)
        prefs.edit().putString(KEY_TEXT, text).apply()
    }

    fun updateSettings(value: TypingSettings) {
        settings = value
        prefs.edit().putString(KEY_SETTINGS, value.toJson().toString()).apply()
    }

    fun updateCountdown(seconds: Int) {
        countdownSeconds = seconds.coerceIn(0, MAX_COUNTDOWN_S)
        prefs.edit().putInt(KEY_COUNTDOWN, countdownSeconds).apply()
    }

    fun saveSnippet() {
        if (text.isBlank()) return
        snippets = (listOf(SnippetCodec.create(text)) + snippets).take(SnippetCodec.MAX_SNIPPETS)
        store.save(snippets)
    }

    fun useSnippet(snippet: Snippet) = updateText(snippet.text)

    fun deleteSnippet(snippet: Snippet) {
        snippets = snippets.filterNot { it.id == snippet.id }
        store.save(snippets)
    }

    fun start() {
        if (text.isNotBlank()) controller.start(text, settings, countdownSeconds)
    }

    fun pause() = controller.pause()

    fun resume() = controller.resume()

    fun stop() = controller.stop()

    override fun onCleared() {
        controller.hid.onStateChanged = null
        if (!controller.active) controller.hid.stop() // a running session keeps the keyboard registered
    }

    private fun loadSettings(): TypingSettings = try {
        TypingSettings.fromJson(JSONObject(prefs.getString(KEY_SETTINGS, null) ?: "{}"))
    } catch (error: JSONException) {
        TypingSettings()
    }

    companion object {
        const val MAX_TEXT_LENGTH = 60_000
        const val MAX_COUNTDOWN_S = 30
        private const val DEFAULT_COUNTDOWN_S = 3
        private const val KEY_TEXT = "text"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_COUNTDOWN = "countdown"
        private val ACTIVE_PHASES = setOf(RunPhase.COUNTDOWN, RunPhase.TYPING, RunPhase.PAUSED)
    }
}

/** A short sentence for the status card. */
fun HidState.describe(): String = when {
    !supported -> error ?: "This phone can't act as a Bluetooth keyboard."
    host != null -> "Connected to $host"
    registered -> "Ready. Pair this phone from the other device's Bluetooth settings, then connect below."
    else -> error ?: "Starting Bluetooth…"
}
