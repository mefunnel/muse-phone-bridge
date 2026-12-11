package com.muse.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager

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

    // Tablet build only: hold a bright wake lock while the server runs
    // so the screen never sleeps mid-task (the tablet's screen timeout
    // is short). Released in onDestroy when the server stops.
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val isTablet = BuildConfig.FLAVOR == "tablet"
        val appName = if (isTablet) "MuseTabletBridge" else "MusePhoneBridge"
        val deviceWord = if (isTablet) "tablet" else "phone"
        val channelId = "bridge"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, appName, NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("$appName running")
            .setContentText("Muse can operate this $deviceWord until you stop it.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(1, notification)
        if (isTablet && wakeLock == null) {
            try {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                    "MuseTabletBridge::keep-screen-on"
                ).apply { acquire() }
            } catch (_: Exception) {
                wakeLock = null
            }
        }
        if (!isRunning()) {
            val prefs = getSharedPreferences("bridge", Context.MODE_PRIVATE)
            var token = prefs.getString("token", null)
            if (token == null) {
                token = java.util.UUID.randomUUID().toString()
                prefs.edit().putString("token", token).apply()
            }
            try {
                server = CommandServer(token, applicationContext).apply { start() }
                // v0.8.0: Firestore command sync — the companion
                // controller executor. Starts with the server so the
                // tablet picks up Firestore commands while it runs.
                FirestoreSync.start()
            } catch (e: Exception) {
                server = null
            }
        }
        if (isTablet) {
            // Auto-boost on server start (tablet build): free RAM before
            // work begins, so the tablet is clean every time the server
            // starts (including the boot auto-start). Best effort on a
            // background thread — boost() sleeps ~2s and must not block
            // the main thread; if the accessibility service is not up
            // yet (instance null) it just skips.
            Thread {
                try {
                    BridgeAccessibilityService.instance?.boost()
                } catch (_: Exception) {
                }
            }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            FirestoreSync.stop()
        } catch (_: Exception) {
        }
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        server = null
        try {
            wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        super.onDestroy()
    }
}
