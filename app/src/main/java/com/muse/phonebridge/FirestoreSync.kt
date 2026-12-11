package com.muse.phonebridge

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * v0.8.0: Firestore command sync — the companion-controller executor.
 * Polls the `commands` collection in the MuseLink Firebase project
 * (REST API, no Firebase SDK) for documents with status == "pending",
 * runs each one on the device through the bridge's own runCommand,
 * then writes the result back (status done/failed + result text).
 *
 * This is what lets Slate control the tablet: Slate (or Judy) writes a
 * command document to Firestore from the cloud, this tablet picks it
 * up within seconds and executes it. No Tailscale reachability needed
 * on the writer's side — only this device talks to the bridge.
 *
 * Polling every 3s. The lock (who may drive) is still coordinated on
 * the MuseLink board / lock.txt; this sync only executes commands.
 * Firestore is in test mode (open read/write) — tighten rules later.
 */
object FirestoreSync {
    private const val TAG = "FirestoreSync"
    private const val PROJECT_ID = "muselink-2f8a4"
    // Firebase client API key (from google-services.json). Client keys
    // are embedded in apps by design; the real protection is the
    // Firestore rules, not this key. Do not use it for server-side
    // admin work — it cannot do that.
    private const val API_KEY = "AIzaSyBBPXcziT8F8J5f65IKl_JEIBT_3dO9MAY"
    private const val BASE =
        "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"
    private const val POLL_MS = 3000L

    @Volatile var running = false
    private var thread: Thread? = null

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
        val docs = listJson.optJSONArray("documents") ?: return
        for (i in 0 until docs.length()) {
            val doc = docs.getJSONObject(i)
            val fields = doc.optJSONObject("fields") ?: continue
            val status = fields.optJSONObject("status")?.optString("stringValue") ?: continue
            if (status != "pending") continue
            val docName = doc.optString("name")
            val docId = docName.substringAfterLast("/")
            // Claim it so a second poller (or a retry) does not grab it.
            patchDoc(docId, JSONObject().apply {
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
            patchDoc(docId, JSONObject().apply {
                put("status", JSONObject().put("stringValue", if (ok) "done" else "failed"))
                put("result", JSONObject().put("stringValue", result.toString()))
            })
            Log.i(TAG, "command $docId action=${req.optString("action")} ok=$ok")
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
            if (conn.responseCode != 200) {
                Log.w(TAG, "GET failed: ${conn.responseCode}")
                return null
            }
            JSONObject(conn.inputStream.bufferedReader().readText())
        } catch (e: Exception) {
            Log.w(TAG, "GET error", e)
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun patchDoc(docId: String, fields: JSONObject) {
        val masks = fields.keys().asSequence().toList()
        val maskQuery = masks.joinToString("&") { "updateMask.fieldPaths=$it" }
        val urlStr = "$BASE/commands/$docId?$maskQuery&key=$API_KEY"
        val body = JSONObject().put("fields", fields).toString()
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "PATCH"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.bufferedWriter().use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) Log.w(TAG, "PATCH $docId -> $code")
        } catch (e: Exception) {
            Log.w(TAG, "PATCH $docId error", e)
        } finally {
            conn.disconnect()
        }
    }
}
