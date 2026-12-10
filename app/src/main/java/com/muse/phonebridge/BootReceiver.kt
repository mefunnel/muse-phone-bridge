package com.muse.phonebridge

import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver

/**
 * v0.6.3: start the voice assistant when the phone boots, so "Jarvis"
 * works without opening the app — like Siri / Gemini. If no
 * Picovoice AccessKey is saved yet, the service shows the hint and
 * waits for the key instead of crashing.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            context.startForegroundService(
                Intent(context, FloatingChatService::class.java)
            )
        }
    }
}
