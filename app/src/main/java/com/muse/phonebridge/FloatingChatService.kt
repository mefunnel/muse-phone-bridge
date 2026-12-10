package com.muse.phonebridge

import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineException
import ai.picovoice.porcupine.PorcupineManager
import ai.picovoice.porcupine.PorcupineManagerCallback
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
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * v0.6.3: voice assistant, automatic like Siri / Gemini. No floating
 * icon, no chat sheet — the phone just listens for the wake word.
 *
 * Say "Jarvis" anywhere, any time: the assistant hears it, listens
 * to the command that follows, sends it to Muse, and speaks the
 * reply back. Then it goes back to listening for "Jarvis".
 *
 * How it works: Picovoice Porcupine (on-device wake word engine,
 * free tier) watches the mic for "Jarvis" — audio never leaves the
 * phone for this part. On wake, Android speech recognition hears
 * the command (Thai), the bridge server forwards it to Muse's cloud
 * side, and the reply comes back and is spoken aloud. The full
 * exchange also lands in the main chat, so nothing is lost.
 *
 * Needs a free Picovoice AccessKey (console.picovoice.ai — sign up,
 * copy the key, paste it in the app's field under button 10). Without
 * a key the service cannot start the wake word engine.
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

    private var porcupineManager: PorcupineManager? = null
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
        startForeground(2, buildNotification())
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
        try { recognizer?.destroy() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        running = false
        bubbleShown = false
        super.onDestroy()
    }

    // ---- wake word (Porcupine, on-device) ----
    private fun accessKey(): String? =
        getSharedPreferences("bridge", Context.MODE_PRIVATE)
            .getString("picovoice_key", null)?.trim()?.takeIf { it.isNotEmpty() }

    private fun startWakeWord() {
        val key = accessKey()
        if (key == null) {
            statusLine = "ใส่ Picovoice AccessKey ในแอปก่อน (ช่องใต้ปุ่ม 10)"
            updateNotification()
            Toast.makeText(this, statusLine, Toast.LENGTH_LONG).show()
            return
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            statusLine = "ต้องอนุญาตไมโครโฟนก่อน (ปุ่ม 10 ในแอป)"
            updateNotification()
            Toast.makeText(this, statusLine, Toast.LENGTH_LONG).show()
            return
        }
        try {
            porcupineManager = PorcupineManager.Builder()
                .setAccessKey(key)
                .setKeywords(arrayOf(Porcupine.BuiltInKeyword.JARVIS))
                .setSensitivity(0.6f)
                .build(applicationContext, PorcupineManagerCallback { onWakeWord() })
            porcupineManager?.start()
            statusLine = "กำลังรอคำว่า Jarvis…"
            updateNotification()
        } catch (e: PorcupineException) {
            statusLine = "เริ่มฟังคำปลุกไม่ได้: ${e.message?.take(60)}"
            updateNotification()
            Toast.makeText(this, statusLine, Toast.LENGTH_LONG).show()
        }
    }

    private fun stopWakeWord() {
        try { porcupineManager?.stop() } catch (_: Exception) {}
        try { porcupineManager?.delete() } catch (_: Exception) {}
        porcupineManager = null
    }

    private fun restartWakeWord() {
        if (!running) return
        try { porcupineManager?.start() } catch (_: Exception) {
            // Manager was deleted or failed; rebuild it.
            stopWakeWord()
            startWakeWord()
            return
        }
        statusLine = "กำลังรอคำว่า Jarvis…"
        updateNotification()
    }

    private fun onWakeWord() {
        // Porcupine holds the mic; stop it before speech recognition.
        try { porcupineManager?.stop() } catch (_: Exception) {}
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
                    null, if (voiceOn) "🔇 ปิดเสียง" else "🔊 เปิดเสียง", togglePending
                ).build()
            )
            .addAction(
                Notification.Action.Builder(null, "หยุด", stopPending).build()
            )
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(2, buildNotification())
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
