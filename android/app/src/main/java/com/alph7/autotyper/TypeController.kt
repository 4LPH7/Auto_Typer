package com.alph7.autotyper

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.alph7.autotyper.engine.TypingEngine
import com.alph7.autotyper.engine.TypingListener
import com.alph7.autotyper.hid.HidKeyboard
import kotlin.concurrent.thread

enum class RunPhase { READY, COUNTDOWN, TYPING, PAUSED, DONE, STOPPED, KILLED, FAILED }

/**
 * Runs one typing session at a time over the Bluetooth keyboard and exposes its progress to the screen.
 * A foreground service ([TypeService]) keeps the process alive while a session runs.
 */
class TypeController(private val app: Application) {
    val hid = HidKeyboard(app)

    var phase by mutableStateOf(RunPhase.READY)
        private set
    var done by mutableIntStateOf(0)
        private set
    var total by mutableIntStateOf(0)
        private set
    var countdown by mutableIntStateOf(0)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    @Volatile private var engine: TypingEngine? = null

    val active: Boolean get() = engine != null

    private val listener = object : TypingListener {
        override fun onCountdown(remaining: Int) {
            countdown = remaining
            phase = RunPhase.COUNTDOWN
        }

        override fun onProgress(done: Int, total: Int) {
            this@TypeController.done = done
            this@TypeController.total = total
            phase = if (engine?.isPaused == true) RunPhase.PAUSED else RunPhase.TYPING
        }

        override fun onComplete(elapsedSeconds: Double, iterations: Int) {
            val current = engine
            phase = when {
                current?.isKilled == true -> RunPhase.KILLED
                current?.isStopped == true -> RunPhase.STOPPED
                else -> RunPhase.DONE
            }
            if (hid.skipped > 0) {
                message = "${hid.skipped} characters can't be typed over Bluetooth and were skipped."
            }
        }
    }

    /** The phone's own master switch for Bluetooth typing; the kill switch turns it off. */
    var armed by mutableStateOf(true)

    /**
     * Starts typing [text] after [countdownMs] (0 = at once). Returns false if a session is running,
     * the switch is off (Standby) or Bluetooth access is missing.
     */
    fun start(text: String, settings: TypingSettings, countdownMs: Int): Boolean {
        if (!armed || !hid.hasPermission()) return false
        val created = TypingEngine(hid, listener)
        synchronized(this) {
            if (engine != null) return false
            engine = created
        }
        done = 0
        total = 0
        message = null
        phase = if (countdownMs > 0) RunPhase.COUNTDOWN else RunPhase.TYPING
        hid.resetSkipped()
        val service = Intent(app, TypeService::class.java)
        ContextCompat.startForegroundService(app, service)
        thread(name = "auto-typer") {
            try {
                created.run(text, settings, countdownMs)
            } catch (error: Exception) { // the writer failed (e.g. the host went away): tell the person
                message = error.message ?: "Typing stopped unexpectedly."
                phase = RunPhase.FAILED
            } finally {
                synchronized(this) { engine = null }
                app.stopService(service)
            }
        }
        return true
    }

    fun pause() {
        engine?.pause()
        if (active) phase = RunPhase.PAUSED
    }

    fun resume() {
        engine?.resume()
        if (active) phase = RunPhase.TYPING
    }

    fun stop() {
        engine?.stop()
    }

    /** Kill switch: stop at once (the writer releases every key) and go to Standby. */
    fun kill() {
        armed = false
        engine?.kill()
    }
}
