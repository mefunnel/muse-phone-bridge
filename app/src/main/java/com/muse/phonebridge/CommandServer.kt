package com.muse.phonebridge

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tiny HTTP server on port 8080.
 * Reach it only over the private Tailscale network (100.x) or the
 * phone's own Wi-Fi LAN address. Every request must carry the token
 * shown in MainActivity as header X-Bridge-Token.
 *
 * POST /command  {"action":"launch|tap_text|type_text|tap_xy|swipe|drag_hold|back|home|ui",
 *                 "package":"com.ainate.ai.video.generate",
 *                 "text":"Generate", "x":540, "y":1200, "x2":540, "y2":400}
 *                 drag_hold also takes "hold_ms" (default 3000) and
 *                 "move_ms" (default 300): drag x,y -> x2,y2, then
 *                 hold the finger at x2,y2 for hold_ms (joysticks).
 * GET  /status   {"ok":true,"service":true,"package":"..."}
 * GET  /ui       {"ok":true,"ui":"...visible text..."}
 */
class CommandServer(private val token: String, private val context: android.content.Context) : NanoHTTPD(8080) {

    companion object {
        // Current server, so the Firestore sync (v0.8.0) can run
        // commands through the same runCommand the HTTP bridge uses.
        @Volatile var instance: CommandServer? = null
    }

    init {
        instance = this
    }

    override fun serve(session: IHTTPSession): Response {
        // Token via header X-Bridge-Token (all endpoints), or via
        // ?token= query param for GET /cmd only, so a browser (e.g.
        // Slate's device browser, which cannot set a custom header)
        // can trigger one action by visiting a URL. The token in a
        // URL is less private than in a header; /cmd is the only
        // endpoint that accepts it, and the bridge stays reachable
        // only over the private Tailscale/LAN network.
        val isCmd = session.method == Method.GET && session.uri == "/cmd"
        val queryToken = session.parameters["token"]?.firstOrNull()
        val authed = session.headers["x-bridge-token"] == token ||
            (isCmd && queryToken == token)
        if (!authed) {
            return json(401, JSONObject().put("ok", false).put("error", "bad token"))
        }
        return try {
            when {
                session.method == Method.GET && session.uri == "/status" -> {
                    val svc = BridgeAccessibilityService.instance
                    json(200, JSONObject().apply {
                        put("ok", true)
                        put("service", svc != null)
                        put("package", BridgeAccessibilityService.lastEventPackage ?: JSONObject.NULL)
                        put("mouse_shown", svc?.mouseShown ?: false)
                        put("mouse_x", svc?.cursorX ?: 0)
                        put("mouse_y", svc?.cursorY ?: 0)
                        put("mouse_error", svc?.mouseError ?: JSONObject.NULL)
                        put("capture_on", ScreenCaptureService.instance != null)
                        put("capture_has_frame", ScreenCaptureService.lastBitmap != null)
                        put("capture_error", ScreenCaptureService.lastError ?: JSONObject.NULL)
                        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
                        put("music_volume", am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                        put("music_volume_max", am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC))
                        put("battery_pct", svc?.batteryPct() ?: -1)
                        put("brightness", svc?.brightness() ?: -1)
                        put("device_model", android.os.Build.MODEL)
                        val mi = svc?.memoryInfo()
                        put("avail_mem_mb", mi?.availMem?.div(1024 * 1024) ?: -1)
                        put("total_mem_mb", mi?.totalMem?.div(1024 * 1024) ?: -1)
                        put("low_memory", mi?.lowMemory ?: false)
                        put("auto_skip_ads", BridgeAccessibilityService.autoSkipAds)
                        put("notification_listener_on", BridgeNotificationListener.connected)
                        put("can_write_settings", android.provider.Settings.System.canWrite(context))
                        put("flashlight_on", BridgeAccessibilityService.flashlightOn)
                    })
                }
                session.method == Method.GET && session.uri == "/apps" -> {
                    // List every installed app: package, label, whether it
                    // can be launched, whether it is a system app.
                    // Lets Muse open apps by name and verify coverage
                    // without guessing package names.
                    val arr = JSONArray()
                    for (info in context.packageManager.getInstalledPackages(0)) {
                        val label = try {
                            info.applicationInfo?.loadLabel(context.packageManager)?.toString() ?: info.packageName
                        } catch (e: Exception) {
                            info.packageName
                        }
                        val launchable = context.packageManager.getLaunchIntentForPackage(info.packageName) != null
                        val system = (info.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                        arr.put(JSONObject().apply {
                            put("package", info.packageName)
                            put("label", label)
                            put("launchable", launchable)
                            put("system", system)
                        })
                    }
                    json(200, JSONObject().put("ok", true).put("count", arr.length()).put("apps", arr))
                }
                session.method == Method.GET && session.uri == "/notifications" -> {
                    // Recent notifications: ?limit=20 (default), max 50.
                    // Needs the notification listener enabled (button 7
                    // in the app). Notification text can contain message
                    // previews: same care as SMS, never saved to files.
                    val limit = (session.parameters["limit"]?.firstOrNull()?.toIntOrNull() ?: 20).coerceIn(1, 50)
                    if (!BridgeNotificationListener.connected) {
                        return json(403, JSONObject().put("ok", false).put("error", "notification listener not enabled: press button 7 in the app"))
                    }
                    val arr = JSONArray()
                    for (n in BridgeNotificationListener.recent(limit)) {
                        arr.put(JSONObject().apply {
                            put("package", n.pkg)
                            put("title", n.title)
                            put("text", n.text)
                            put("time", n.time)
                        })
                    }
                    json(200, JSONObject().put("ok", true).put("notifications", arr))
                }
                session.method == Method.GET && session.uri == "/files" -> {
                    // List files in a shared folder: ?dir=Download (default),
                    // DCIM, Pictures, Movies, Documents, or a subfolder
                    // like DCIM/Vibes. Token required.
                    val dirName = session.parameters["dir"]?.firstOrNull() ?: "Download"
                    val root = android.os.Environment.getExternalStorageDirectory()
                    val dir = java.io.File(root, dirName)
                    val allowed = setOf("Download", "DCIM", "Pictures", "Movies", "Documents", "Music")
                    val top = dirName.split("/").firstOrNull()
                    if (top !in allowed || dirName.contains("..") || !dir.isDirectory) {
                        return json(400, JSONObject().put("ok", false).put("error", "unknown dir: $dirName"))
                    }
                    val arr = org.json.JSONArray()
                    dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                        arr.put(JSONObject().apply {
                            put("name", f.name)
                            put("size", f.length())
                            put("modified", f.lastModified())
                            put("dir", f.isDirectory)
                        })
                    }
                    json(200, JSONObject().put("ok", true).put("dir", dirName).put("files", arr))
                }
                session.method == Method.GET && session.uri == "/file" -> {
                    // Download one file: ?path=Download/video.mp4
                    // Only inside the allowed shared folders, no "..".
                    val rel = session.parameters["path"]?.firstOrNull()
                        ?: return json(400, JSONObject().put("ok", false).put("error", "missing path"))
                    val root = android.os.Environment.getExternalStorageDirectory()
                    val file = java.io.File(root, rel)
                    val canonical = try { file.canonicalFile } catch (e: Exception) { null }
                    val allowed = setOf("Download", "DCIM", "Pictures", "Movies", "Documents", "Music")
                    val top = rel.split("/").firstOrNull()
                    if (canonical == null || top !in allowed || !canonical.path.startsWith(root.canonicalPath)
                        || !canonical.isFile
                    ) {
                        return json(403, JSONObject().put("ok", false).put("error", "not allowed: $rel"))
                    }
                    val mime = when (canonical.extension.lowercase()) {
                        "mp4", "mkv", "webm" -> "video/mp4"
                        "jpg", "jpeg" -> "image/jpeg"
                        "png" -> "image/png"
                        "webp" -> "image/webp"
                        "mp3" -> "audio/mpeg"
                        "pdf" -> "application/pdf"
                        "txt" -> "text/plain"
                        else -> "application/octet-stream"
                    }
                    // Direct file open first; on Android 14 it can fail with
                    // EACCES for shared media, so fall back to MediaStore.
                    try {
                        return newFixedLengthResponse(
                            Response.Status.OK, mime,
                            java.io.FileInputStream(canonical), canonical.length()
                        ).apply {
                            addHeader("Content-Disposition", "attachment; filename=\"${canonical.name}\"")
                        }
                    } catch (e: Exception) {
                        val stream = openViaMediaStore(canonical.path)
                            ?: return json(500, JSONObject().put("ok", false).put("error", e.message ?: "open failed"))
                        return newChunkedResponse(Response.Status.OK, mime, stream).apply {
                            addHeader("Content-Disposition", "attachment; filename=\"${canonical.name}\"")
                        }
                    }
                }
                session.method == Method.GET && session.uri == "/sms" -> {
                    // List recent inbox SMS: ?limit=10 (default), max 50.
                    // Needs READ_SMS granted via button 6 in the app.
                    val limit = (session.parameters["limit"]?.firstOrNull()?.toIntOrNull() ?: 10).coerceIn(1, 50)
                    val msgs = readSms(limit)
                        ?: return json(403, JSONObject().put("ok", false).put("error", "SMS permission not granted: press button 6 in the app"))
                    val arr = JSONArray()
                    for (m in msgs) {
                        arr.put(JSONObject().apply {
                            put("from", m.from)
                            put("body", m.body)
                            put("date", m.date)
                        })
                    }
                    json(200, JSONObject().put("ok", true).put("messages", arr))
                }
                session.method == Method.GET && session.uri == "/otp" -> {
                    // Find OTP codes in recent SMS: ?minutes=5 (default).
                    // Returns sender, code, date and a short snippet only.
                    val minutes = (session.parameters["minutes"]?.firstOrNull()?.toIntOrNull() ?: 5).coerceIn(1, 60)
                    val msgs = readSms(30)
                        ?: return json(403, JSONObject().put("ok", false).put("error", "SMS permission not granted: press button 6 in the app"))
                    val since = System.currentTimeMillis() - minutes * 60_000L
                    val codeRe = Regex("\\b\\d{4,8}\\b")
                    val arr = JSONArray()
                    for (m in msgs) {
                        if (m.date < since) continue
                        val code = codeRe.findAll(m.body).map { it.value }.firstOrNull() ?: continue
                        arr.put(JSONObject().apply {
                            put("from", m.from)
                            put("code", code)
                            put("date", m.date)
                            put("snippet", m.body.take(80))
                        })
                        if (arr.length() >= 5) break
                    }
                    json(200, JSONObject().put("ok", true).put("codes", arr))
                }
                session.method == Method.GET && session.uri == "/stream" -> {
                    // Live MJPEG stream of the phone screen:
                    // multipart/x-mixed-replace, one long-lived connection,
                    // so Muse sees motion without a new HTTP round trip
                    // per frame. ?seconds=30 (default, max 120),
                    // ?scale=0.5 (default), ?fps=8 (default, max 15).
                    // ?auto=1: adaptive quality, like dynamic resolution in
                    // cloud gaming — scale steps down when frames are slow
                    // to deliver, steps back up when they are fast.
                    val seconds = (session.parameters["seconds"]?.firstOrNull()?.toIntOrNull() ?: 30).coerceIn(1, 120)
                    val auto = session.parameters["auto"]?.firstOrNull() == "1"
                    val scaleSteps = floatArrayOf(0.6f, 0.5f, 0.4f, 0.3f)
                    var scaleIdx = 1
                    val fixedScale = session.parameters["scale"]?.firstOrNull()?.toFloatOrNull() ?: 0.5f
                    val fps = (session.parameters["fps"]?.firstOrNull()?.toIntOrNull() ?: 8).coerceIn(1, 15)
                    val intervalMs = 1000L / fps
                    val pipedIn = java.io.PipedInputStream(512 * 1024)
                    val pipedOut = java.io.PipedOutputStream(pipedIn)
                    Thread {
                        val deadline = System.currentTimeMillis() + seconds * 1000L
                        var fastFrames = 0
                        try {
                            while (System.currentTimeMillis() < deadline) {
                                val bmp = ScreenCaptureService.lastBitmap
                                if (bmp != null) {
                                    val frameStart = System.currentTimeMillis()
                                    val scale = if (auto) scaleSteps[scaleIdx] else fixedScale
                                    val shot = if (scale in 0.1f..0.99f) {
                                        android.graphics.Bitmap.createScaledBitmap(
                                            bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                                        )
                                    } else bmp
                                    val out = java.io.ByteArrayOutputStream()
                                    shot.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, out)
                                    if (shot != bmp) shot.recycle()
                                    val bytes = out.toByteArray()
                                    val header = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\nX-Scale: $scale\r\n\r\n"
                                    pipedOut.write(header.toByteArray(Charsets.UTF_8))
                                    pipedOut.write(bytes)
                                    pipedOut.write("\r\n".toByteArray(Charsets.UTF_8))
                                    pipedOut.flush()
                                    if (auto) {
                                        val elapsed = System.currentTimeMillis() - frameStart
                                        if (elapsed > 250 && scaleIdx < scaleSteps.size - 1) {
                                            scaleIdx++
                                            fastFrames = 0
                                        } else if (elapsed < 90) {
                                            fastFrames++
                                            if (fastFrames >= 8 && scaleIdx > 0) {
                                                scaleIdx--
                                                fastFrames = 0
                                            }
                                        } else {
                                            fastFrames = 0
                                        }
                                    }
                                }
                                Thread.sleep(intervalMs)
                            }
                        } catch (e: Exception) {
                            // Client disconnected or pipe closed: stop streaming.
                        } finally {
                            try { pipedOut.close() } catch (_: Exception) {}
                        }
                    }.apply { isDaemon = true; start() }
                    newChunkedResponse(
                        Response.Status.OK,
                        "multipart/x-mixed-replace; boundary=frame",
                        pipedIn
                    ).apply {
                        addHeader("Cache-Control", "no-cache")
                    }
                }
                session.method == Method.GET && session.uri == "/screen" -> {
                    // One round trip for a full cycle: ui dump + small JPEG
                    // screenshot (base64) + mouse state, so Muse does not
                    // need separate /ui and /screenshot calls.
                    val svc = BridgeAccessibilityService.instance
                    val bmp = ScreenCaptureService.lastBitmap
                    var img: String? = null
                    if (bmp != null) {
                        val scale = session.parameters["scale"]?.firstOrNull()?.toFloatOrNull() ?: 0.5f
                        val shot = if (scale in 0.1f..0.99f) {
                            android.graphics.Bitmap.createScaledBitmap(
                                bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                            )
                        } else bmp
                        val out = java.io.ByteArrayOutputStream()
                        shot.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                        img = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
                        if (shot != bmp) shot.recycle()
                    }
                    json(200, JSONObject().apply {
                        put("ok", true)
                        put("package", BridgeAccessibilityService.lastEventPackage ?: JSONObject.NULL)
                        put("ui", svc?.dumpUi() ?: "")
                        put("mouse_shown", svc?.mouseShown ?: false)
                        put("mouse_x", svc?.cursorX ?: 0)
                        put("mouse_y", svc?.cursorY ?: 0)
                        put("image_b64", img ?: JSONObject.NULL)
                        put("capture_error", ScreenCaptureService.lastError ?: JSONObject.NULL)
                    })
                }
                session.method == Method.GET && session.uri == "/screenshot" -> {
                    val bmp = ScreenCaptureService.lastBitmap
                        ?: return json(503, JSONObject().put("ok", false).put("error", "no frame yet: allow screen capture in the app first"))
                    // Fast mode for live control: ?scale=0.5&format=jpg
                    // returns a small JPEG (~40KB) instead of a full PNG
                    // (~500KB), so Muse sees the screen much sooner.
                    val scale = session.parameters["scale"]?.firstOrNull()?.toFloatOrNull() ?: 1f
                    val format = session.parameters["format"]?.firstOrNull() ?: "png"
                    val shot = if (scale in 0.1f..0.99f) {
                        android.graphics.Bitmap.createScaledBitmap(
                            bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                        )
                    } else bmp
                    val out = java.io.ByteArrayOutputStream()
                    if (format == "jpg") {
                        shot.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                    } else {
                        shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    }
                    val bytes = out.toByteArray()
                    if (shot != bmp) shot.recycle()
                    newFixedLengthResponse(
                        Response.Status.OK, if (format == "jpg") "image/jpeg" else "image/png",
                        java.io.ByteArrayInputStream(bytes), bytes.size.toLong()
                    )
                }
                session.method == Method.GET && session.uri == "/ui" -> {
                    val svc = BridgeAccessibilityService.instance
                    json(200, JSONObject().apply {
                        put("ok", svc != null)
                        put("ui", svc?.dumpUi() ?: "")
                    })
                }
                session.method == Method.GET && session.uri == "/cmd" -> {
                    // v0.7.3: one action by URL, for a browser that
                    // cannot POST JSON or set a header (Slate's device
                    // browser). Example:
                    // /cmd?token=...&action=tap_xy&x=100&y=200
                    // Query params map to the runCommand JSON fields.
                    // Nested actions (tap_sequence, wait_then) are not
                    // supported here; use POST /command for those.
                    val req = JSONObject()
                    val p = session.parameters
                    fun s(name: String): String? = p[name]?.firstOrNull()
                    s("action")?.let { req.put("action", it) }
                    s("text")?.let { req.put("text", it) }
                    s("package")?.let { req.put("package", it) }
                    s("direction")?.let { req.put("direction", it) }
                    s("x")?.toDoubleOrNull()?.let { req.put("x", it) }
                    s("y")?.toDoubleOrNull()?.let { req.put("y", it) }
                    s("x2")?.toDoubleOrNull()?.let { req.put("x2", it) }
                    s("y2")?.toDoubleOrNull()?.let { req.put("y2", it) }
                    s("ms")?.toIntOrNull()?.let { req.put("ms", it) }
                    s("hold_ms")?.toLongOrNull()?.let { req.put("hold_ms", it) }
                    s("move_ms")?.toLongOrNull()?.let { req.put("move_ms", it) }
                    s("timeout_ms")?.toIntOrNull()?.let { req.put("timeout_ms", it) }
                    s("level")?.toIntOrNull()?.let { req.put("level", it) }
                    s("fade_ms")?.toLongOrNull()?.let { req.put("fade_ms", it) }
                    s("out")?.toBooleanStrictOrNull()?.let { req.put("out", it) }
                    s("on")?.toBooleanStrictOrNull()?.let { req.put("on", it) }
                    s("enabled")?.toBooleanStrictOrNull()?.let { req.put("enabled", it) }
                    s("bring_front")?.toBooleanStrictOrNull()?.let { req.put("bring_front", it) }
                    json(200, runCommand(req))
                }
                session.method == Method.POST && session.uri == "/batch" -> {
                    // Run several actions in one HTTP round trip, e.g.
                    // {"actions":[{"action":"mouse_move","x":100,"y":200},
                    //  {"action":"sleep","ms":150},{"action":"mouse_click"}]}
                    // v0.6.9: "stop_on_error":true stops at the first
                    // failed step so a long script does not run blind
                    // after a miss; per-action "retry":N retries a
                    // flaky step (400ms apart, max 5). Defaults keep
                    // the old behaviour (run everything, no retries).
                    val req = readJsonBody(session)
                    val actions = req.optJSONArray("actions") ?: org.json.JSONArray()
                    val stopOnError = req.optBoolean("stop_on_error", false)
                    val results = org.json.JSONArray()
                    var stoppedAt = -1
                    for (i in 0 until actions.length()) {
                        val act = actions.getJSONObject(i)
                        val retries = act.optInt("retry", 0).coerceIn(0, 5)
                        var res = runCommand(act)
                        var attempt = 0
                        while (!res.optBoolean("ok", false) && attempt < retries) {
                            Thread.sleep(400)
                            res = runCommand(act)
                            attempt++
                        }
                        results.put(res)
                        if (stopOnError && !res.optBoolean("ok", false)) { stoppedAt = i; break }
                    }
                    val out = JSONObject().put("ok", true).put("results", results)
                    if (stoppedAt >= 0) out.put("stopped_at", stoppedAt)
                    json(200, out)
                }
                session.method == Method.POST && session.uri == "/command" -> {
                    val req = readJsonBody(session)
                    val result = runCommand(req)
                    json(200, result)
                }
                else -> json(404, JSONObject().put("ok", false).put("error", "not found"))
            }
        } catch (e: Exception) {
            Log.e("Bridge", "serve failed", e)
            json(500, JSONObject().put("ok", false).put("error", e.message ?: "error"))
        }
    }

    /** Read a JSON POST body as raw bytes and decode UTF-8 explicitly.
     *  NanoHTTPD's parseBody decodes postData with the wrong charset, so
     *  multi-byte text (e.g. Thai) arrives as one U+FFFD per byte and
     *  tap_text can never match it. Callers must not call parseBody
     *  first, it would consume the stream. */
    private fun readJsonBody(session: IHTTPSession): JSONObject {
        return try {
            val len = session.headers["content-length"]?.toIntOrNull() ?: 0
            val buf = ByteArray(len)
            var off = 0
            val input = session.inputStream
            while (off < len) {
                val r = input.read(buf, off, len - off)
                if (r < 0) break
                off += r
            }
            JSONObject(String(buf, 0, off, Charsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private data class SmsMsg(val from: String, val body: String, val date: Long)

    /** Read recent inbox SMS. Returns null when READ_SMS is not granted. */
    private fun readSms(limit: Int): List<SmsMsg>? {
        return try {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.READ_SMS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return null
            val uri = android.provider.Telephony.Sms.Inbox.CONTENT_URI
            val cursor = context.contentResolver.query(
                uri,
                arrayOf(
                    android.provider.Telephony.Sms.ADDRESS,
                    android.provider.Telephony.Sms.BODY,
                    android.provider.Telephony.Sms.DATE
                ),
                null, null,
                "${android.provider.Telephony.Sms.DATE} DESC LIMIT $limit"
            ) ?: return emptyList()
            val out = mutableListOf<SmsMsg>()
            cursor.use {
                val iFrom = it.getColumnIndex(android.provider.Telephony.Sms.ADDRESS)
                val iBody = it.getColumnIndex(android.provider.Telephony.Sms.BODY)
                val iDate = it.getColumnIndex(android.provider.Telephony.Sms.DATE)
                while (it.moveToNext()) {
                    out.add(SmsMsg(
                        it.getString(iFrom) ?: "",
                        it.getString(iBody) ?: "",
                        it.getLong(iDate)
                    ))
                }
            }
            out
        } catch (e: Exception) {
            null
        }
    }

    /** Open a shared media file through MediaStore when direct file access is denied. */
    private fun openViaMediaStore(path: String): java.io.InputStream? {
        return try {
            val uri = android.provider.MediaStore.Files.getContentUri("external")
            val cursor = context.contentResolver.query(
                uri,
                arrayOf(android.provider.MediaStore.MediaColumns._ID),
                "${android.provider.MediaStore.MediaColumns.DATA}=?",
                arrayOf(path), null
            ) ?: return null
            cursor.use {
                if (!it.moveToFirst()) return null
                val id = it.getLong(0)
                val fileUri = android.content.ContentUris.withAppendedId(uri, id)
                context.contentResolver.openInputStream(fileUri)
            }
        } catch (e: Exception) {
            null
        }
    }

    fun runCommand(req: JSONObject): JSONObject {
        val svc = BridgeAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error", "accessibility service not on")
        val action = req.optString("action")
        // v0.7.2 wait_then: filled only when that action runs, so the
        // response can report whether the trigger fired and what the
        // chained action returned.
        var waitThenTriggered = false
        var waitThenResult: JSONObject? = null
        val ok = when (action) {
            "launch" -> svc.launchApp(req.optString("package"))
            "tap_text" -> svc.tapText(req.optString("text"))
            "type_text" -> svc.typeText(req.optString("text"))
            "tap_xy" -> svc.tapXY(req.optDouble("x").toFloat(), req.optDouble("y").toFloat())
            "tap_sequence" -> {
                // v0.7.1: {"action":"tap_sequence","points":[{"x":..,"y":..},...],
                // "interval_ms":100,"tap_ms":50} — many taps, one dispatch.
                val arr = req.optJSONArray("points") ?: org.json.JSONArray()
                val pts = ArrayList<Pair<Float, Float>>()
                for (i in 0 until minOf(arr.length(), 100)) {
                    val p = arr.optJSONObject(i) ?: continue
                    pts.add(p.optDouble("x").toFloat() to p.optDouble("y").toFloat())
                }
                svc.tapSequence(pts, req.optLong("interval_ms", 100), req.optLong("tap_ms", 50))
            }
            "swipe" -> svc.swipe(
                req.optDouble("x").toFloat(), req.optDouble("y").toFloat(),
                req.optDouble("x2").toFloat(), req.optDouble("y2").toFloat()
            )
            "drag_hold" -> svc.dragHold(
                req.optDouble("x").toFloat(), req.optDouble("y").toFloat(),
                req.optDouble("x2").toFloat(), req.optDouble("y2").toFloat(),
                req.optLong("hold_ms", 3000), req.optLong("move_ms", 300)
            )
            "back" -> svc.back()
            "home" -> svc.home()
            "recents" -> svc.recents()
            "lock_screen" -> svc.lockScreen()
            "power_dialog" -> svc.powerDialog()
            "clipboard_get" -> true
            "clipboard_set" -> svc.clipboardSet(req.optString("text"))
            "boost" -> svc.boost()
            "auto_skip" -> { BridgeAccessibilityService.autoSkipAds = req.optBoolean("enabled", true); true }
            "volume_up" -> svc.volumeUp()
            "volume_down" -> svc.volumeDown()
            "volume_set" -> svc.volumeSet(req.optInt("level", 10), req.optLong("fade_ms", 150))
            "fling" -> svc.fling(
                req.optDouble("x").toFloat(), req.optDouble("y").toFloat(),
                req.optDouble("x2").toFloat(), req.optDouble("y2").toFloat()
            )
            "wait_for_text" -> svc.waitForText(req.optString("text"), req.optInt("timeout_ms", 15000).toLong())
            "wait_then" -> {
                // v0.7.2: local trigger — wait for text, then run one
                // action immediately on-device, with no cloud round trip
                // in between. {"action":"wait_then","text":"Create",
                // "timeout_ms":30000,"then":{"action":"tap_xy","x":400,"y":800}}
                // The wait polls the accessibility tree locally (300ms);
                // the chained action fires within milliseconds of the
                // text appearing. This is the first local see-decide-act
                // step toward game-level responsiveness.
                val found = svc.waitForText(req.optString("text"), req.optInt("timeout_ms", 15000).toLong())
                val thenJson = req.optJSONObject("then")
                if (found && thenJson != null) {
                    waitThenTriggered = true
                    waitThenResult = runCommand(thenJson)
                    waitThenResult?.optBoolean("ok", false) ?: false
                } else {
                    found
                }
            }
            "mouse_show" -> svc.showMouse()
            "mouse_move" -> svc.moveMouse(req.optInt("x", 360), req.optInt("y", 800))
            "mouse_click" -> svc.clickMouse()
            "mouse_hide" -> svc.hideMouse()
            "scroll" -> svc.scroll(req.optString("direction", "forward"))
            "long_press" -> svc.longPress(req.optDouble("x").toFloat(), req.optDouble("y").toFloat())
            "pinch" -> svc.pinch(
                req.optBoolean("out", true),
                req.optDouble("x", 360.0).toFloat(), req.optDouble("y", 800.0).toFloat()
            )
            "brightness_set" -> svc.setBrightness(req.optInt("level", 128))
            "flashlight" -> svc.flashlight(req.optBoolean("on", true))
            "sleep" -> { Thread.sleep(req.optInt("ms", 200).toLong()); true }
            "ui" -> true
            else -> return JSONObject().put("ok", false).put("error", "unknown action: $action")
        }
        return JSONObject().apply {
            put("ok", ok)
            put("action", action)
            if (action == "ui") put("ui", svc.dumpUi())
            if (action == "clipboard_get") put("text", svc.clipboardGet(req.optBoolean("bring_front", false)) ?: JSONObject.NULL)
            if (action == "boost") svc.lastBoost?.let { put("boost", it) }
            if (action == "tap_sequence") put("count", req.optJSONArray("points")?.length() ?: 0)
            if (action == "drag_hold") {
                put("hold_ms", req.optLong("hold_ms", 3000))
                put("move_ms", req.optLong("move_ms", 300))
            }
            if (action == "wait_then") {
                put("triggered", waitThenTriggered)
                waitThenResult?.let { put("then", it) }
            }
            if (action.startsWith("volume")) {
                put("volume", svc.musicVolume())
                put("volume_max", svc.musicVolumeMax())
            }
            if (action == "tap_text" || action == "type_text") {
                put("detail", BridgeAccessibilityService.lastActionDetail)
            }
            if (action == "brightness_set") {
                put("brightness", svc.brightness())
                put("can_write_settings", android.provider.Settings.System.canWrite(context))
            }
            if (action == "flashlight") {
                put("flashlight_on", BridgeAccessibilityService.flashlightOn)
            }
            put("package", BridgeAccessibilityService.lastEventPackage ?: JSONObject.NULL)
        }
    }

    private fun json(code: Int, obj: JSONObject): Response =
        newFixedLengthResponse(Response.Status.lookup(code), "application/json", obj.toString())
}
