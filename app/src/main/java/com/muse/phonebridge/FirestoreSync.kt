package com.muse.phonebridge

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * v0.9.0: Firestore middleware — the shared command bus, rebuilt.
 * This is the "ตัวกลาง" Judy and Slate both use to control the tablet
 * together, at the same time.
 *
 * How simultaneous control works: both Judy and Slate write command
 * documents to the `commands` collection whenever they want. This
 * tablet pulls them IN ORDER (by the server createTime) and runs them
 * ONE AT A TIME, so simultaneous writes never conflict — they just
 * queue up and run in turn, and each result goes back to its sender.
 * Two taps cannot land in the same millisecond (one screen, one
 * AccessibilityService), but the queue makes it feel simultaneous.
 *
 * Screen state (so Slate can SEE like Judy): after every command, and
 * as a heartbeat, the tablet publishes the current UI dump to the
 * `state/screen` document (ui text + foreground package + updatedAt).
 * Slate reads it to find button coordinates and verify results,
 * instead of guessing blind.
 *
 * Lock (for multi-step flows): writers claim exclusive control by
 * writing the `lock/control` document {holder, expiresAt}. The tablet
 * respects it — a command from someone else waits (stays pending)
 * while the lock is held and unexpired. Single commands do not need
 * the lock; the queue already orders them.
 *
 * REST API, no Firebase SDK. Polls every 3s. Firestore is in test
 * mode (open read/write) — tighten rules later.
 */
object FirestoreSync {
    private const val TAG = "FirestoreSync"
    private const val PROJECT_ID = "muselink-2f8a4"
    // Firebase client API key, injected at build time from the
    // FIRESTORE_API_KEY GitHub Secret (see build.gradle.kts +
    // .github/workflows/build.yml). It is NOT in source control.
    // Client keys are embedded in apps by design; the real protection
    // is the Firestore rules, not this key. Do not use it for
    // server-side admin work — it cannot do that.
    private val API_KEY: String
        get() = BuildConfig.FIRESTORE_API_KEY
    private const val BASE =
        "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"
    private const val POLL_MS = 3000L
    private const val SCREEN_HEARTBEAT_MS = 15000L
    private const val MAX_UI_CHARS = 8000

    @Volatile var running = false
    private var thread: Thread? = null
    @Volatile private var lastScreenPublish = 0L

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            while (running) {
                try {
                    pollOnce()
                } catch (e: Exception) {
                    Log.e(TAG, "poll failed", e)
                }
                try {
                    Thread.sleep(POLL_MS)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }, "firestore-sync").apply { isDaemon = true; start() }
        Log.i(TAG, "FirestoreSync started (project $PROJECT_ID)")
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        Log.i(TAG, "FirestoreSync stopped")
    }

    private fun pollOnce() {
        val listJson = httpGet("$BASE/commands?pageSize=20&key=$API_KEY") ?: return
        val docsArr = listJson.optJSONArray("documents") ?: return
        // Queue: pending commands in server-create order (oldest first).
        val pending = ArrayList<JSONObject>()
        for (i in 0 until docsArr.length()) {
            val doc = docsArr.getJSONObject(i)
            val fields = doc.optJSONObject("fields") ?: continue
            val status = fields.optJSONObject("status")?.optString("stringValue") ?: continue
            if (status == "pending") pending.add(doc)
        }
        pending.sortBy { it.optString("createTime", "") }
        for (doc in pending) {
            if (!running) return
            val fields = doc.optJSONObject("fields") ?: continue
            val docName = doc.optString("name")
            val docId = docName.substringAfterLast("/")
            val from = fields.optJSONObject("from")?.optString("stringValue") ?: ""
            // Lock: if someone else holds an unexpired lock, wait.
            if (isLockedByOther(from)) {
                Log.i(TAG, "command $docId deferred: locked by another holder")
                continue
            }
            // Claim it so a second poller (or a retry) does not grab it.
            patchDoc("commands", docId, JSONObject().apply {
                put("status", JSONObject().put("stringValue", "running"))
            })
            val req = commandJson(fields)
            val server = CommandServer.instance
            val result = if (server != null) {
                server.runCommand(req)
            } else {
                JSONObject().put("ok", false).put("error", "bridge server not running")
            }
            val ok = result.optBoolean("ok", false)
            patchDoc("commands", docId, JSONObject().apply {
                put("status", JSONObject().put("stringValue", if (ok) "done" else "failed"))
                put("result", JSONObject().put("stringValue", result.toString()))
            })
            Log.i(TAG, "command $docId from=$from action=${req.optString("action")} ok=$ok")
            // Publish the new screen state so the sender can verify.
            publishScreen()
        }
        // Heartbeat: publish screen state regularly even with no command.
        if (System.currentTimeMillis() - lastScreenPublish > SCREEN_HEARTBEAT_MS) {
            publishScreen()
        }
    }

    /** True when the lock/control doc names another holder, unexpired. */
    private fun isLockedByOther(from: String): Boolean {
        return try {
            val lockJson = httpGet("$BASE/lock/control?key=$API_KEY") ?: return false
            val fields = lockJson.optJSONObject("fields") ?: return false
            val holder = fields.optJSONObject("holder")?.optString("stringValue") ?: return false
            if (holder.isEmpty() || holder == "free" || holder == from) return false
            val expiresAt = fields.optJSONObject("expiresAt")?.optString("integerValue")?.toLongOrNull()
                ?: return false
            System.currentTimeMillis() < expiresAt
        } catch (e: Exception) {
            Log.w(TAG, "lock check failed", e)
            false
        }
    }

    /** Publish the current screen (UI dump + foreground app) to state/screen. */
    private fun publishScreen() {
        try {
            val svc = BridgeAccessibilityService.instance
            val ui = svc?.dumpUi(MAX_UI_CHARS) ?: ""
            val pkg = svc?.rootInActiveWindow?.packageName?.toString() ?: ""
            val now = System.currentTimeMillis()
            val fields = JSONObject().apply {
                put("ui", JSONObject().put("stringValue", ui))
                put("package", JSONObject().put("stringValue", pkg))
                put("updatedAt", JSONObject().put("integerValue", now.toString()))
            }
            // state/screen is a single document; create or overwrite it.
            // Use PATCH with the full field set (create-if-missing via POST
            // is awkward for a fixed id, so PATCH first and fall back to
            // a create call when the doc does not exist yet).
            val patched = patchDoc("state", "screen", fields)
            if (!patched) {
                createDoc("state", "screen", fields)
            }
            lastScreenPublish = now
        } catch (e: Exception) {
            Log.w(TAG, "publishScreen failed", e)
        }
    }

    /** Build the runCommand JSON from a Firestore document's fields. */
    private fun commandJson(fields: JSONObject): JSONObject {
        val req = JSONObject()
        req.put("action", fields.optJSONObject("action")?.optString("stringValue") ?: "")
        for (key in listOf("text", "package", "direction")) {
            fields.optJSONObject(key)?.optString("stringValue")?.let { req.put(key, it) }
        }
        for (key in listOf("x", "y", "x2", "y2")) {
            val f = fields.optJSONObject(key) ?: continue
            val d = f.optDouble("doubleValue", Double.NaN)
            if (!d.isNaN()) req.put(key, d)
            else f.optString("integerValue")?.toDoubleOrNull()?.let { req.put(key, it) }
        }
        for (key in listOf("ms", "timeout_ms", "level")) {
            val f = fields.optJSONObject(key) ?: continue
            val iv = f.optString("integerValue")?.toIntOrNull()
            if (iv != null) req.put(key, iv)
            else {
                val d = f.optDouble("doubleValue", Double.NaN)
                if (!d.isNaN()) req.put(key, d.toInt())
            }
        }
        for (key in listOf("out", "on", "enabled", "bring_front")) {
            if (fields.has(key)) {
                req.put(key, fields.optJSONObject(key)?.optBoolean("booleanValue", false) ?: false)
            }
        }
        return req
    }

    private fun httpGet(urlStr: String): JSONObject? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            if (conn.responseCode != 200) return null
            JSONObject(conn.inputStream.bufferedReader().readText())
        } catch (e: Exception) {
            Log.w(TAG, "GET error", e)
            null
        } finally {
            conn.disconnect()
        }
    }

    /** PATCH a document's fields. Returns false when the doc is missing (404). */
    private fun patchDoc(collection: String, docId: String, fields: JSONObject): Boolean {
        val masks = fields.keys().asSequence().toList()
        val maskQuery = masks.joinToString("&") { "updateMask.fieldPaths=$it" }
        val urlStr = "$BASE/$collection/$docId?$maskQuery&key=$API_KEY"
        val body = JSONObject().put("fields", fields).toString()
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "PATCH"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Content-Type", "application/json")
        }
        return try {
            conn.outputStream.bufferedWriter().use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) Log.w(TAG, "PATCH $collection/$docId -> $code")
            code in 200..299
        } catch (e: Exception) {
            Log.w(TAG, "PATCH $collection/$docId error", e)
            false
        } finally {
            conn.disconnect()
        }
    }

    /** Create a document with a fixed id (POST ?documentId=...). */
    private fun createDoc(collection: String, docId: String, fields: JSONObject) {
        val urlStr = "$BASE/$collection?documentId=$docId&key=$API_KEY"
        val body = JSONObject().put("fields", fields).toString()
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.bufferedWriter().use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) Log.w(TAG, "POST $collection/$docId -> $code")
        } catch (e: Exception) {
            Log.w(TAG, "POST $collection/$docId error", e)
        } finally {
            conn.disconnect()
        }
    }
}
