package com.muse.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Toast
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * v0.6.4: voice assistant, automatic like Siri / Gemini. No floating
 * icon, no chat sheet — the phone just listens for the wake word.
 *
 * Say "Jarvis" anywhere, any time: the assistant hears it, listens
 * to the command that follows, sends it to Muse, and speaks the
 * reply back. Then it goes back to listening for "Jarvis".
 *
 * Wake word engine is Vosk (open source, Apache 2.0, on-device) —
 * no account, no key, no signup. The small English model
 * (vosk-model-small-en-us-0.15) is downloaded at build time into the
 * APK and copied to the phone's storage on first run. Audio never
 * leaves the phone for wake-word detection. The command itself is
 * heard with Android speech recognition (Thai), forwarded to Muse's
 * cloud side, and the reply comes back and is spoken aloud. The full
 * exchange also lands in the main chat, so nothing is lost.
 *
 * The mic stays on while the assistant runs — Android shows the mic
 * indicator, same as Siri / Gemini. Stop it from the app (button 10
 * toggles) or from the notification's "หยุด" action. Typing stays in
 * the Muse app, as before.
 */
class FloatingChatService : Service() {

    companion object {
        @Volatile
        var running = false

        /** Voice replies spoken aloud (speaker action toggles). */
        @Volatile
        var voiceOn = true

        /** Kept for /status and MainActivity: voice assistant active. */
        @Volatile
        var bubbleShown = false

        const val ACTION_TOGGLE_VOICE = "com.muse.phonebridge.TOGGLE_VOICE"
        const val ACTION_STOP = "com.muse.phonebridge.STOP_VOICE"
    }

    private var model: Model? = null
    private var modelInitRunning = false
    private var speechService: SpeechService? = null
    private var voskRecognizer: Recognizer? = null
    private var commandActive = false
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var tts: TextToSpeech? = null
    private var lastReplyId = -1L
    private var lastUserText = ""
    private var lastSendError = ""
    private var statusLine = "กำลังรอคำว่า Jarvis…"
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
        bubbleShown = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("chat", "Voice assistant", NotificationManager.IMPORTANCE_LOW)
        )
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) tts?.language = Locale("th", "TH")
        }
        // v0.6.6: if the full notification (with actions) fails to
        // build, fall back to a minimal one instead of crashing —
        // the service must stay alive to show what went wrong.
        try {
            startForeground(3, buildNotification())
        } catch (e: Throwable) {
            val fallback = Notification.Builder(this, "chat")
                .setContentTitle("Muse — ผู้ช่วยเสียง")
                .setContentText("แจ้งเตือนผิดพลาด: ${e.message?.take(60)}")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build()
            startForeground(3, fallback)
        }
        handler.post(poller)
        startWakeWord()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_VOICE -> {
                voiceOn = !voiceOn
                if (!voiceOn) tts?.stop()
                updateNotification()
                Toast.makeText(
                    this,
                    if (voiceOn) "เปิดเสียงตอบกลับแล้ว" else "ปิดเสียงตอบกลับแล้ว",
                    Toast.LENGTH_SHORT
                ).show()
            }
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        stopWakeWord()
        try { model?.close() } catch (_: Exception) {}
        model = null
        try { recognizer?.destroy() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        running = false
        bubbleShown = false
        super.onDestroy()
    }

    // ---- wake word (Vosk, on-device, no account/key) ----
    private fun ensureModelReady(onReady: () -> Unit) {
        if (model != null) {
            onReady()
            return
        }
        if (modelInitRunning) return
        modelInitRunning = true
        Thread {
            try {
                val dest = File(filesDir, "model")
                if (!File(dest, "conf/model.conf").exists()) {
                    copyAssets("model-en-us-small", dest)
                }
                // v0.6.6: verify the model is complete BEFORE loading
                // it — a missing/corrupt file can crash the process in
                // native code, where no catch (Exception) can save it.
                val need = listOf("conf/model.conf", "am/final.mdl")
                for (f in need) {
                    if (!File(dest, f).exists()) {
                        throw IllegalStateException("model file missing: $f")
                    }
                }
                val sizeMb = dest.walkTopDown().filter { it.isFile }
                    .sumOf { it.length() } / (1024 * 1024)
                if (sizeMb < 20) {
                    throw IllegalStateException("model incomplete: ${sizeMb}MB")
                }
                model = Model(dest.absolutePath)
                modelInitRunning = false
                handler.post { if (running) onReady() }
            } catch (e: Throwable) {
                // v0.6.6: catch Throwable, not just Exception — a
                // missing native library throws UnsatisfiedLinkError
                // (an Error), which used to kill the whole app.
                modelInitRunning = false
                handler.post {
                    statusLine = "เตรียมโมเดลเสียงไม่ได้: ${e.javaClass.simpleName} ${e.message?.take(60)}"
                    updateNotification()
                }
            }
        }.start()
    }

    private fun copyAssets(assetPath: String, dest: File) {
        val list = assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            dest.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            dest.mkdirs()
            for (name in list) copyAssets("$assetPath/$name", File(dest, name))
        }
    }

    private val voskListener = object : org.vosk.android.RecognitionListener {
        override fun onPartialResult(hypothesis: String) {
            checkWake(hypothesis, "partial")
        }
        override fun onResult(hypothesis: String) {
            checkWake(hypothesis, "text")
        }
        override fun onFinalResult(hypothesis: String) {
            checkWake(hypothesis, "text")
        }
        override fun onError(e: Exception) {
            // Mic/model hiccup: try listening again shortly.
            handler.postDelayed({ if (running && !commandActive) startWakeWord() }, 1000)
        }
        override fun onTimeout() {
            // No speech for a while: restart listening.
            if (!commandActive) restartWakeWord()
        }
        private fun checkWake(hypothesis: String, key: String) {
            try {
                val text = JSONObject(hypothesis).optString(key, "")
                if (text.contains("jarvis", ignoreCase = true)) onWakeWord()
            } catch (_: Exception) {
            }
        }
    }

    private fun startWakeWord() {
        if (commandActive) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            statusLine = "ต้องอนุญาตไมโครโฟนก่อน (ปุ่ม 10 ในแอป)"
            updateNotification()
            Toast.makeText(this, statusLine, Toast.LENGTH_LONG).show()
            return
        }
        if (model == null && !modelInitRunning) {
            statusLine = "กำลังเตรียมโมเดลเสียงครั้งแรก…"
            updateNotification()
        }
        ensureModelReady {
            if (!running || commandActive) return@ensureModelReady
            try {
                voskRecognizer = Recognizer(model, 16000.0f, "[\"jarvis\"]")
                speechService = SpeechService(voskRecognizer, 16000.0f)
                speechService?.startListening(voskListener)
                statusLine = "กำลังรอคำว่า Jarvis…"
                updateNotification()
            } catch (e: Throwable) {
                // v0.6.6: catch Throwable here too (see above).
                statusLine = "เริ่มฟังคำปลุกไม่ได้: ${e.javaClass.simpleName} ${e.message?.take(60)}"
                updateNotification()
            }
        }
    }

    private fun stopWakeWord() {
        try { speechService?.stop() } catch (_: Exception) {}
        try { speechService?.shutdown() } catch (_: Exception) {}
        speechService = null
        voskRecognizer = null
    }

    private fun restartWakeWord() {
        commandActive = false
        if (!running) return
        stopWakeWord()
        startWakeWord()
    }

    private fun onWakeWord() {
        if (commandActive) return
        commandActive = true
        // Vosk holds the mic; stop it before speech recognition.
        stopWakeWord()
        statusLine = "ได้ยินแล้ว — พูดคำสั่งได้เลย"
        updateNotification()
        speak("ว่าไง")
        startListening()
    }

    // ---- notification (status + actions, no floating icon) ----
    private fun buildNotification(): Notification {
        val toggleIntent = Intent(this, FloatingChatService::class.java).apply {
            action = ACTION_TOGGLE_VOICE
        }
        val togglePending = PendingIntent.getService(
            this, 1, toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, FloatingChatService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "chat")
            .setContentTitle("Muse — ผู้ช่วยเสียง (พูดว่า Jarvis)")
            .setContentText(statusLine)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(
                        this, android.R.drawable.ic_btn_speak_now
                    ),
                    if (voiceOn) "🔇 ปิดเสียง" else "🔊 เปิดเสียง", togglePending
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(
                        this, android.R.drawable.ic_delete
                    ),
                    "หยุด", stopPending
                ).build()
            )
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(3, buildNotification())
    }

    // ---- bridge server (same phone) ----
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
                statusLine = "Muse: ${text.take(80)}"
                updateNotification()
                if (voiceOn) speak(text)
                restartWakeWord()
            }
        }.start()
    }

    private fun speak(text: String) {
        try {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
        } catch (_: Exception) {
        }
    }

    private fun sendMessage(text: String) {
        lastUserText = text
        statusLine = "กำลังรอคำตอบ…"
        updateNotification()
        Thread {
            val id = postChatSend(text)
            if (id < 0) {
                handler.post {
                    statusLine = "ส่งไม่ได้: $lastSendError"
                    updateNotification()
                    restartWakeWord()
                }
            }
        }.start()
    }

    // ---- voice input (Thai speech recognition) ----
    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusLine = "เครื่องนี้ใช้การรู้จำเสียงไม่ได้"
            updateNotification()
            restartWakeWord()
            return
        }
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    statusLine = "กำลังฟังคำสั่ง…"
                    updateNotification()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    listening = false
                    statusLine = "กำลังรอคำตอบ…"
                    updateNotification()
                }
                override fun onError(error: Int) {
                    listening = false
                    // No speech / unclear: go back to wake-word listening.
                    restartWakeWord()
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (heard.isNotBlank()) sendMessage(heard)
                    else restartWakeWord()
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
    }
}
