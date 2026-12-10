package com.muse.phonebridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var tokenText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.statusText)
        tokenText = findViewById(R.id.tokenText)

        val prefs = getSharedPreferences("bridge", Context.MODE_PRIVATE)
        var token = prefs.getString("token", null)
        if (token == null) {
            token = UUID.randomUUID().toString()
            prefs.edit().putString("token", token).apply()
        }
        tokenText.text = "Token (give this to Muse, keep it private): $token"

        findViewById<Button>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.captureButton).setOnClickListener {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), 1001)
        }
        findViewById<Button>(R.id.overlayButton).setOnClickListener {
            startActivity(Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            ))
        }
        findViewById<Button>(R.id.mediaButton).setOnClickListener {
            // Let Muse pull files (videos/photos) from shared folders.
            val perms = mutableListOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO
            )
            if (android.os.Build.VERSION.SDK_INT <= 32) {
                perms.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            requestPermissions(perms.toTypedArray(), 1002)
        }
        findViewById<Button>(R.id.smsButton).setOnClickListener {
            // Let Muse read OTP codes from SMS for signups.
            requestPermissions(
                arrayOf(android.Manifest.permission.READ_SMS),
                1003
            )
        }
        findViewById<Button>(R.id.startButton).setOnClickListener {
            // The foreground service owns the server now (v0.6.0): it
            // starts it if needed and ignores a second start, so the
            // status can no longer lie about it being stopped.
            startService(Intent(this, BridgeForegroundService::class.java))
            refreshStatus()
        }
        findViewById<Button>(R.id.stopButton).setOnClickListener {
            stopService(Intent(this, BridgeForegroundService::class.java))
            refreshStatus()
        }
        findViewById<Button>(R.id.notificationButton).setOnClickListener {
            // Let Muse see notifications (OTP arrived, render done,
            // message in). The user toggles this app on in the list.
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<Button>(R.id.brightnessButton).setOnClickListener {
            // Let Muse set screen brightness directly (the Settings
            // slider cannot be dragged by the bridge). Opens the
            // "modify system settings" screen for this app.
            startActivity(Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:$packageName")
            ))
        }
        findViewById<Button>(R.id.cameraButton).setOnClickListener {
            // Camera permission, for the flashlight.
            requestPermissions(
                arrayOf(android.Manifest.permission.CAMERA),
                1004
            )
        }
        findViewById<Button>(R.id.floatingChatButton).setOnClickListener {
            // v0.6.3: voice assistant (wake word "Jarvis"), no floating
            // icon. Button toggles it on/off. Also asks for the mic.
            if (FloatingChatService.running) {
                stopService(Intent(this, FloatingChatService::class.java))
            } else {
                requestPermissions(
                    arrayOf(android.Manifest.permission.RECORD_AUDIO),
                    1005
                )
                startForegroundService(Intent(this, FloatingChatService::class.java))
            }
            refreshStatus()
        }
        // v0.6.3: Picovoice AccessKey for the "Jarvis" wake word (free
        // from console.picovoice.ai). Stored on the phone only, never
        // sent anywhere except Porcupine's key check. Saving it starts
        // the voice assistant right away if it is not running.
        val picoKeyInput = findViewById<EditText>(R.id.picoKeyInput)
        picoKeyInput.setText(prefs.getString("picovoice_key", "") ?: "")
        findViewById<Button>(R.id.savePicoKeyButton).setOnClickListener {
            val key = picoKeyInput.text.toString().trim()
            prefs.edit().putString("picovoice_key", key).apply()
            if (key.isEmpty()) {
                Toast.makeText(this, "ลบ AccessKey แล้ว", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "บันทึก AccessKey แล้ว", Toast.LENGTH_SHORT).show()
                if (!FloatingChatService.running) {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.RECORD_AUDIO),
                        1005
                    )
                    startForegroundService(Intent(this, FloatingChatService::class.java))
                }
            }
            refreshStatus()
        }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == Activity.RESULT_OK && data != null) {
            // Keep the capture token in static fields: re-parcelling the
            // result Intent through a service Intent can break its token.
            ScreenCaptureService.resultCode = resultCode
            ScreenCaptureService.resultData = data
            startForegroundService(Intent(this, ScreenCaptureService::class.java))
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        val svcOn = BridgeAccessibilityService.instance != null
        val serverOn = BridgeForegroundService.isRunning()
        val ips = localIps().joinToString(", ")
        statusText.text = "Status: server=${if (serverOn) "running" else "stopped"} " +
            "accessibility=${if (svcOn) "on" else "OFF"} " +
            "notifications=${if (BridgeNotificationListener.connected) "on" else "off"} " +
            "chat=${if (FloatingChatService.bubbleShown) "on" else "off"} ips=$ips :8080"
    }

    private fun localIps(): List<String> {
        val out = mutableListOf<String>()
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val intf = en.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) out.add(a.hostAddress ?: "")
                }
            }
        } catch (_: Exception) {
        }
        return out
    }
}
