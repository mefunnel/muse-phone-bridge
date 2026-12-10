package com.muse.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Keeps the bridge server alive while the app is in the background.
 *
 * v0.6.0: this service OWNS the server (previously MainActivity held
 * it in an instance field, so after the activity was recreated the app
 * showed "server=stopped" even though the server thread was still
 * running — and pressing START again would try to bind port 8080
 * twice). The server lives in a static field here and survives
 * activity recreation; start is a no-op when it is already running.
 */
class BridgeForegroundService : Service() {

    companion object {
        @Volatile
        var server: CommandServer? = null
            private set

        fun isRunning(): Boolean = try {
            server?.isAlive() == true
        } catch (_: Exception) {
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channelId = "bridge"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "MusePhoneBridge", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("MusePhoneBridge running")
            .setContentText("Muse can operate this phone until you stop it.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(1, notification)
        if (!isRunning()) {
            val prefs = getSharedPreferences("bridge", Context.MODE_PRIVATE)
            var token = prefs.getString("token", null)
            if (token == null) {
                token = java.util.UUID.randomUUID().toString()
                prefs.edit().putString("token", token).apply()
            }
            try {
                server = CommandServer(token, applicationContext).apply { start() }
            } catch (e: Exception) {
                server = null
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        server = null
        super.onDestroy()
    }
}
