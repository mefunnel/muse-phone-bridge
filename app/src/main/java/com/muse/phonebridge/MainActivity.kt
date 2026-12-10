package com.muse.phonebridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class MainActivity : AppCompatActivity() {

    companion object {
        /** The resumed activity, if any, so the bridge can ask the
         *  system to dismiss the keyguard from the lock screen. */
        @Volatile
        var current: MainActivity? = null
            private set
    }

    private var server: CommandServer? = null
    private lateinit var statusText: TextView
    private lateinit var tokenText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Let this activity appear over the lock screen and turn the
        // screen on when launched, so the bridge can wake the phone
        // and reach the unlock prompt from the lock screen.
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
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
            if (server == null) {
                server = CommandServer(token!!, this).apply { start() }
                startService(Intent(this, BridgeForegroundService::class.java))
            }
            refreshStatus()
        }
        findViewById<Button>(R.id.stopButton).setOnClickListener {
            server?.stop()
            server = null
            stopService(Intent(this, BridgeForegroundService::class.java))
            refreshStatus()
        }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        current = this
        refreshStatus()
    }

    override fun onPause() {
        if (current == this) current = null
        super.onPause()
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
        val ips = localIps().joinToString(", ")
        statusText.text = "Status: server=${if (server != null) "running" else "stopped"} " +
            "accessibility=${if (svcOn) "on" else "OFF"} ips=$ips :8080"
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
