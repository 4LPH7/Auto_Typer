package com.alph7.autotyper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Keeps the app running in the foreground while a typing session runs, so it continues with the screen off.
 * The notification's Pause, Resume and Stop buttons call back into [TypeController].
 */
class TypeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as AutoTyperApp).controller
        when (intent?.action) {
            ACTION_PAUSE -> controller.pause()
            ACTION_RESUME -> controller.resume()
            ACTION_STOP -> controller.stop()
            ACTION_KILL -> controller.kill()
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(controller.phase == RunPhase.PAUSED),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        return START_NOT_STICKY
    }

    private fun notification(paused: Boolean): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Typing", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PENDING_FLAGS)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Auto Typer")
            .setContentText(if (paused) "Paused" else "Typing on your connected device")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(if (paused) action("Resume", ACTION_RESUME, 1) else action("Pause", ACTION_PAUSE, 2))
            .addAction(action("Stop", ACTION_STOP, 3))
            .addAction(action("Kill", ACTION_KILL, 4))
            .build()
    }

    private fun action(label: String, action: String, requestCode: Int): NotificationCompat.Action {
        val intent = Intent(this, TypeService::class.java).setAction(action)
        val pending = PendingIntent.getService(this, requestCode, intent, PENDING_FLAGS)
        return NotificationCompat.Action.Builder(0, label, pending).build()
    }

    companion object {
        private const val CHANNEL_ID = "typing"
        private const val NOTIFICATION_ID = 1
        private const val PENDING_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        private const val ACTION_PAUSE = "com.alph7.autotyper.PAUSE"
        private const val ACTION_RESUME = "com.alph7.autotyper.RESUME"
        private const val ACTION_STOP = "com.alph7.autotyper.STOP"
        private const val ACTION_KILL = "com.alph7.autotyper.KILL"
    }
}
