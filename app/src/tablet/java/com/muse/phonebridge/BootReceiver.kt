package com.muse.phonebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Tablet build only (lives in app/src/tablet, so the phone build never
 * gets it): start the bridge server automatically after boot, so Muse
 * can operate the tablet without the user opening the app and pressing
 * START first. The server still needs the per-install token and is
 * only reachable over Tailscale / home WiFi.
 *
 * Note: screen capture still needs the user to press button 4 once
 * after a reboot — Android does not let MediaProjection survive one.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            context.startForegroundService(Intent(context, BridgeForegroundService::class.java))
        }
    }
}
