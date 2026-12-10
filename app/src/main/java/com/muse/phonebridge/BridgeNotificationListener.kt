package com.muse.phonebridge

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * v0.6.0: read the phone's notifications so Muse knows when something
 * happens (an OTP arrives, a Vibes render finishes, a message comes
 * in) instead of polling the screen. The user enables it once in
 * Settings > Notifications > Notification access (button 7 in the app).
 * Only the bridge server can read the list (token required), and it is
 * reachable only over the private Tailscale network or home Wi-Fi LAN.
 * Notification text can contain message previews, so it is treated
 * with the same care as SMS: never saved to files, only used for the
 * user's own tasks.
 */
class BridgeNotificationListener : NotificationListenerService() {

    companion object {
        data class Notif(val pkg: String, val title: String, val text: String, val time: Long)

        private val lock = Any()
        private val list = mutableListOf<Notif>()

        /** True while the system has this listener connected. */
        @Volatile
        var connected = false

        fun recent(limit: Int): List<Notif> =
            synchronized(lock) { list.takeLast(limit).reversed() }

        private fun add(n: Notif) = synchronized(lock) {
            list.add(n)
            while (list.size > 50) list.removeAt(0)
        }
    }

    override fun onListenerConnected() {
        connected = true
    }

    override fun onListenerDisconnected() {
        connected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        // Skip our own foreground notification.
        if (pkg == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        add(Notif(pkg, title, text, sbn.postTime))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}
}
