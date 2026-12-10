package com.muse.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * v0.6.0: floating chat bubble — talk to Muse without opening the Muse
 * app. Tap the bubble to open a small chat panel: type a message, or
 * tap the mic and speak (Thai speech recognition, on-device Google
 * service). Replies are read aloud when voice mode is on.
 *
 * How it works: the panel sends messages to the bridge server on this
 * phone (POST /chat_send) and polls it for Muse's reply
 * (GET /chat_reply). Muse's cloud side checks the inbox every few
 * minutes and writes its reply back, so answers arrive with a short
 * delay instead of instantly. The same exchange also lands in the
 * main chat, so nothing is lost.
 */
class FloatingChatService : Service() {

    companion object {
        @Volatile
        var running = false

        @Volatile
        var bubbleShown = false
    }

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var panel: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var msgLayout: LinearLayout? = null
    private var msgScroll: ScrollView? = null
    private var input: EditText? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var voiceOn = true
    private var lastReplyId = -1L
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
            .setContentText("Tap the bubble to talk to Muse.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(2, notification)
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) tts?.language = Locale("th", "TH")
        }
        showBubble()
        handler.post(poller)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        try { recognizer?.destroy() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        hidePanel()
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null
        bubbleShown = false
        running = false
        super.onDestroy()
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
                addMessage("Muse: $text")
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

    // ---- bubble ----
    private fun showBubble() {
        if (bubble != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "ต้องอนุญาตวาดทับแอปก่อน (ปุ่ม 3 ในแอป)", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        val size = 140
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
        val view = TextView(this).apply {
            text = "💬"
            textSize = 44f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0E7490"))
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    moved = false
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
                    if (!moved) showPanel()
                    true
                }
                else -> false
            }
        }
        try {
            wm.addView(view, params)
            bubble = view
            bubbleParams = params
            bubbleShown = true
        } catch (e: Exception) {
            Toast.makeText(this, "เปิดหน้าต่างลอยไม่ได้: $e", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    // ---- chat panel ----
    private fun showPanel() {
        if (panel != null) return
        val params = WindowManager.LayoutParams(
            660, 1000,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 80
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            setPadding(16, 16, 16, 16)
        }
        // Title row: voice toggle, collapse, close.
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val title = TextView(this).apply {
            text = "คุยกับ Muse"
            textSize = 18f
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val voiceBtn = Button(this).apply { text = if (voiceOn) "เสียง: เปิด" else "เสียง: ปิด" }
        voiceBtn.setOnClickListener {
            voiceOn = !voiceOn
            voiceBtn.text = if (voiceOn) "เสียง: เปิด" else "เสียง: ปิด"
            if (!voiceOn) tts?.stop()
        }
        val collapseBtn = Button(this).apply { text = "—" }
        collapseBtn.setOnClickListener { hidePanel() }
        val closeBtn = Button(this).apply { text = "✕" }
        closeBtn.setOnClickListener { stopSelf() }
        titleRow.addView(title)
        titleRow.addView(voiceBtn)
        titleRow.addView(collapseBtn)
        titleRow.addView(closeBtn)
        root.addView(titleRow)

        // Messages.
        msgLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        msgScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(msgLayout)
        }
        root.addView(msgScroll)
        addMessage("พิมพ์หรือพูดได้เลย — คำตอบจะขึ้นที่นี่ (อาจช้าเล็กน้อย)")

        // Input row: text field, mic, send.
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        input = EditText(this).apply {
            hint = "พิมพ์ข้อความ…"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val micBtn = Button(this).apply { text = "🎤" }
        micBtn.setOnClickListener { startListening() }
        val sendBtn = Button(this).apply { text = "ส่ง" }
        sendBtn.setOnClickListener { sendTyped() }
        inputRow.addView(input)
        inputRow.addView(micBtn)
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        try {
            wm.addView(root, params)
            panel = root
            panelParams = params
        } catch (e: Exception) {
            Toast.makeText(this, "เปิดกล่องแชทไม่ได้: $e", Toast.LENGTH_LONG).show()
        }
    }

    private fun hidePanel() {
        panel?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panel = null
        panelParams = null
    }

    private fun addMessage(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.BLACK)
            setPadding(4, 6, 4, 6)
        }
        msgLayout?.addView(tv)
        msgScroll?.post { msgScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun sendTyped() {
        val text = input?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        input?.setText("")
        sendMessage(text)
    }

    private fun sendMessage(text: String) {
        addMessage("คุณ: $text")
        Thread {
            val id = postChatSend(text)
            if (id < 0) {
                handler.post {
                    Toast.makeText(this, "ส่งไม่ได้ — เซิร์ฟเวอร์บริดจ์ไม่ทำงาน", Toast.LENGTH_LONG).show()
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
            Toast.makeText(this, "ต้องอนุญาตไมโครโฟนก่อน (ปุ่ม 10 ในแอป)", Toast.LENGTH_LONG).show()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "เครื่องนี้ใช้การรู้จำเสียงไม่ได้", Toast.LENGTH_LONG).show()
            return
        }
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    handler.post {
                        Toast.makeText(this@FloatingChatService, "ฟังไม่ชัด ลองพูดใหม่อีกครั้ง", Toast.LENGTH_SHORT).show()
                    }
                }
                override fun onResults(results: Bundle?) {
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
            Toast.makeText(this@FloatingChatService, "กำลังฟัง… พูดได้เลย", Toast.LENGTH_SHORT).show()
        }
    }
}
