package com.alph7.autotyper

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.alph7.autotyper.net.ClipMode
import com.alph7.autotyper.net.readClip
import kotlinx.coroutines.launch

/** Quick Settings tile: send the phone's clipboard to the PC in use with one tap. */
class ClipboardTileService : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        // A tile can't read the clipboard (Android 10+): a brief, focusable activity does it.
        val intent = Intent(this, ClipboardSendActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}

/**
 * Translucent trampoline for the tile: once it has window focus it may read the clipboard, sends
 * it, shows the result as a toast and closes. A clip marked private asks first.
 */
class ClipboardSendActivity : ComponentActivity() {
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        started = savedInstanceState?.getBoolean(STARTED) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STARTED, started)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || started) return
        started = true
        val clip = readClip(this)
        when {
            clip == null -> finishWith("Your clipboard is empty.")
            clip.sensitive -> AlertDialog.Builder(this)
                .setTitle("Send a private clip?")
                .setMessage("The app that copied this marked it private, like a password. Send it to your PC anyway?")
                .setPositiveButton("Send") { _, _ -> send(clip.text) }
                .setNegativeButton("Cancel") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            else -> send(clip.text)
        }
    }

    private fun send(text: String) {
        lifecycleScope.launch {
            finishWith((application as AutoTyperApp).sendClip(text, ClipMode.CLIPBOARD).message)
        }
    }

    private fun finishWith(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    private companion object {
        const val STARTED = "started"
    }
}
