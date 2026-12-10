package com.muse.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * v0.6.1: floating chat, Siri-style. A small round orb (drag it
 * anywhere, long-press it to remove it). Tap it and a compact sheet
 * opens at the bottom and starts listening right away — voice first,
 * like Siri. Speak, and the reply is shown and spoken back. Type in
 * the field when speaking is not convenient. The speaker button
 * turns voice replies on/off.
 *
 * How it works: the sheet sends messages to the bridge server on this
 * phone (POST /chat_send) and polls it for Muse's reply
 * (GET /chat_reply). Muse's cloud side checks the inbox every few
 * minutes and writes its reply back, so answers arrive with a short
 * delay instead of instantly. The same exchange also lands in the
 * main chat, so nothing is lost.
 *
 * The overlay views are static: if the system restarts this service,
 * the new instance removes the old overlay instead of adding a
 * second orb on top of it (v0.6.0 showed two bubbles).
 */
class FloatingChatService : Service() {

    companion object {
        @Volatile
        var running = false

        @Volatile
        var bubbleShown = false

        /** Voice replies spoken aloud (speaker button toggles). */
        @Volatile
        var voiceOn = true

        private var bubbleView: View? = null
        private var bubbleParams: WindowManager.LayoutParams? = null
        private var panelView: View? = null
        private var panelParams: WindowManager.LayoutParams? = null
    }

    private lateinit var wm: WindowManager
    private var exchangeText: TextView? = null
    private var statusText: TextView? = null
    private var input: EditText? = null
    private var micBtn: Button? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var lastReplyId = -1L
    private var lastUserText = ""
    private var lastSendError = ""
    private val handler = Handler(Looper.getMainLooper())

    private val poller = object : Runnable {
        override fun run() {
            pollReply()
            handler.postDelayed(this, 3000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("chat", "Floating chat", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, "chat")
            .setContentTitle("Muse floating chat")
            .setContentText("Tap the orb to talk to Muse.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(2, notification)
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) tts?.language = Locale("th", "TH")
        }
        // Remove any overlay left by a previous instance of this service,
        // so a restart never leaves two orbs on screen.
        removeOverlays()
        showBubble()
        handler.post(poller)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        try { recognizer?.destroy() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        removeOverlays()
        running = false
        super.onDestroy()
    }

    private fun removeOverlays() {
        panelView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panelView = null
        panelParams = null
        exchangeText = null
        statusText = null
        input = null
        micBtn = null
        bubbleView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubbleView = null
        bubbleParams = null
        bubbleShown = false
    }

    // ---- bridge server address (same phone) ----
    private fun token(): String? =
        getSharedPreferences("bridge", Context.MODE_PRIVATE).getString("token", null)

    private fun postChatSend(text: String): Long {
        val tok = token() ?: return -1
        return try {
            val conn = (URL("http://127.0.0.1:8080/chat_send").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Bridge-Token", tok)
                doOutput = true
                connectTimeout = 5000
                readTimeout = 5000
            }
            conn.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)) }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            JSONObject(body).optLong("id", -1)
        } catch (e: Exception) {
            // v0.6.2: keep the reason so the sheet can show it instead
            // of a generic "server not working" message.
            lastSendError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(80)
            -1
        }
    }

    private fun getChatReply(): JSONObject? {
        val tok = token() ?: return null
        return try {
            val conn = (URL("http://127.0.0.1:8080/chat_reply").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("X-Bridge-Token", tok)
                connectTimeout = 5000
                readTimeout = 5000
            }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            JSONObject(body)
        } catch (e: Exception) {
            null
        }
    }

    private fun pollReply() {
        Thread {
            val obj = getChatReply() ?: return@Thread
            val reply = obj.optJSONObject("reply") ?: return@Thread
            val id = reply.optLong("id", -1)
            if (id < 0 || id == lastReplyId) return@Thread
            lastReplyId = id
            val text = reply.optString("text", "")
            handler.post {
                setStatus("พร้อม")
                showExchange(lastUserText, text)
                if (voiceOn) speak(text)
            }
        }.start()
    }

    private fun speak(text: String) {
        try {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
        } catch (_: Exception) {
        }
    }

    // ---- orb ----
    private fun showBubble() {
        if (bubbleView != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "ต้องอนุญาตวาดทับแอปก่อน (ปุ่ม 3 ในแอป)", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        val size = 110
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 500
        }
        val orbBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0E7490"))
        }
        val view = TextView(this).apply {
            text = "🎤"
            textSize = 38f
            gravity = Gravity.CENTER
            background = orbBg
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downAt = 0L
        view.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    downAt = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (dx * dx + dy * dy > 100) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    try { wm.updateViewLayout(view, params) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        // Long-press the orb to remove it completely.
                        if (System.currentTimeMillis() - downAt > 600) stopSelf()
                        else showPanel()
                    }
                    true
                }
                else -> false
            }
        }
        try {
            wm.addView(view, params)
            bubbleView = view
            bubbleParams = params
            bubbleShown = true
        } catch (e: Exception) {
            Toast.makeText(this, "เปิดลูกโป่งลอยไม่ได้: $e", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun hideBubble() {
        bubbleView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubbleView = null
        bubbleParams = null
        bubbleShown = false
    }

    // ---- compact voice-first sheet ----
    private fun showPanel() {
        if (panelView != null) return
        hideBubble()
        val params = WindowManager.LayoutParams(
            660, 480,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 40
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        val sheetBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FFFFFF"))
            cornerRadius = 48f
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = sheetBg
            setPadding(24, 16, 24, 16)
        }
        // Title row: Muse, voice toggle, close.
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val title = TextView(this).apply {
            text = "Muse"
            textSize = 17f
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val voiceBtn = Button(this).apply { text = if (voiceOn) "🔊" else "🔇" }
        voiceBtn.setOnClickListener {
            voiceOn = !voiceOn
            voiceBtn.text = if (voiceOn) "🔊" else "🔇"
            if (!voiceOn) tts?.stop()
        }
        val closeBtn = Button(this).apply { text = "✕" }
        closeBtn.setOnClickListener { hidePanel() }
        titleRow.addView(title)
        titleRow.addView(voiceBtn)
        titleRow.addView(closeBtn)
        root.addView(titleRow)

        // Status line.
        statusText = TextView(this).apply {
            text = "พร้อม"
            textSize = 14f
            setTextColor(Color.parseColor("#64748B"))
        }
        root.addView(statusText)

        // Last exchange only (keeps the sheet small).
        exchangeText = TextView(this).apply {
            text = "แตะไมค์แล้วพูดได้เลย"
            textSize = 16f
            setTextColor(Color.BLACK)
            maxLines = 4
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = 8; bottomMargin = 8 }
        }
        root.addView(exchangeText)

        // Bottom row: mic, text field, send.
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        micBtn = Button(this).apply { text = "🎤" }
        micBtn?.setOnClickListener {
            if (listening) stopListening() else startListening()
        }
        input = EditText(this).apply {
            hint = "พิมพ์…"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sendBtn = Button(this).apply { text = "ส่ง" }
        sendBtn.setOnClickListener { sendTyped() }
        inputRow.addView(micBtn)
        inputRow.addView(input)
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        try {
            wm.addView(root, params)
            panelView = root
            panelParams = params
        } catch (e: Exception) {
            Toast.makeText(this, "เปิดแผงแชทไม่ได้: $e", Toast.LENGTH_LONG).show()
            showBubble()
            return
        }
        // Voice first: start listening as soon as the sheet opens.
        startListening()
    }

    private fun hidePanel() {
        stopListening()
        panelView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panelView = null
        panelParams = null
        exchangeText = null
        statusText = null
        input = null
        micBtn = null
        showBubble()
    }

    private fun setStatus(text: String) {
        statusText?.text = text
    }

    private fun showExchange(userText: String, replyText: String) {
        exchangeText?.text = if (userText.isBlank()) replyText
            else "คุณ: $userText\nMuse: $replyText"
    }

    private fun sendTyped() {
        val text = input?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        input?.setText("")
        sendMessage(text)
    }

    private fun sendMessage(text: String) {
        lastUserText = text
        setStatus("กำลังรอคำตอบ…")
        showExchange(text, "")
        exchangeText?.text = "คุณ: $text"
        Thread {
            val id = postChatSend(text)
            if (id < 0) {
                handler.post {
                    setStatus("ส่งไม่ได้: $lastSendError")
                    Toast.makeText(this, "ส่งไม่ได้: $lastSendError", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ---- voice input (Thai speech recognition) ----
    private fun startListening() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            setStatus("ต้องอนุญาตไมโครโฟนก่อน (ปุ่ม 10 ในแอป)")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("เครื่องนี้ใช้การรู้จำเสียงไม่ได้")
            return
        }
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    micBtn?.text = "⏹"
                    setStatus("กำลังฟัง…")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    listening = false
                    micBtn?.text = "🎤"
                    setStatus("กำลังรอคำตอบ…")
                }
                override fun onError(error: Int) {
                    listening = false
                    micBtn?.text = "🎤"
                    setStatus("ฟังไม่ชัด แตะไมค์พูดใหม่อีกครั้ง")
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    micBtn?.text = "🎤"
                    val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (heard.isNotBlank()) sendMessage(heard)
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
            }
            startListening(intent)
        }
    }

    private fun stopListening() {
        if (!listening) return
        try { recognizer?.stopListening() } catch (_: Exception) {}
        listening = false
        micBtn?.text = "🎤"
    }
}
