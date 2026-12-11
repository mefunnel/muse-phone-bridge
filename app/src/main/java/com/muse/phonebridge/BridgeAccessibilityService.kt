package com.muse.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * v0.1: minimal, text-first control.
 * - launch: open an app by package name
 * - tap_text: tap the first clickable node whose text matches
 * - type_text: type into the currently focused editable field
 * - tap_xy / swipe: raw gestures (coordinates are in screen pixels)
 * - back / home: system global actions
 * - ui: dump visible text, so Muse can see what is on screen
 *        without a screenshot (screenshots need MediaProjection,
 *        deliberately left out of v0.1).
 */
class BridgeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: BridgeAccessibilityService? = null
            private set

        @Volatile
        var lastEventPackage: String? = null

        /** Auto-skip video ads in YouTube / YT Music (default on). */
        @Volatile
        var autoSkipAds = true

        @Volatile
        var lastSkipMs = 0L

        /** Diagnostic detail of the last tap_text / type_text attempt,
         *  so Muse can see exactly which step failed instead of
         *  guessing (tap_text kept returning false on Vibes even though
         *  the button was visible in the dump). */
        @Volatile
        var lastActionDetail: String = ""

        /** Flashlight state (set via setTorchMode). */
        @Volatile
        var flashlightOn = false
    }

    // ---- floating mouse cursor (v0.1.3) ----
    private var cursorView: View? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    @Volatile var cursorX: Int = 360
        private set
    @Volatile var cursorY: Int = 800
        private set
    val mouseShown: Boolean get() = cursorView != null

    override fun onServiceConnected() {
        instance = this
    }

    /** Draw a small teal arrow/circle that follows Muse's mouse. */
    private class CursorView(ctx: Context) : View(ctx) {
        private val ring = Paint().apply {
            color = Color.parseColor("#0E7490"); style = Paint.Style.STROKE; strokeWidth = 6f; isAntiAlias = true
        }
        private val dot = Paint().apply {
            color = Color.parseColor("#0E7490"); style = Paint.Style.FILL; isAntiAlias = true
        }
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f
            canvas.drawCircle(cx, cy, 18f, ring)
            canvas.drawCircle(cx, cy, 6f, dot)
        }
    }

    @Volatile var mouseError: String? = null
        private set
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // WindowManager view ops must run on the main thread; the HTTP
    // server runs on its own threads, so post them there.
    fun showMouse(): Boolean {
        if (cursorView != null) return true
        if (!Settings.canDrawOverlays(this)) { mouseError = "overlay permission not granted"; return false }
        // Wait briefly for the view to exist so a move/click in the same
        // batch right after show does not run before the cursor exists.
        val ready = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val size = 48
                val params = WindowManager.LayoutParams(
                    size, size,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    // x/y must be absolute screen coords, not center offsets,
                    // otherwise the visible cursor lands far from the real tap.
                    // v0.6.10: FLAG_LAYOUT_IN_SCREEN makes the overlay use
                    // full-screen coords; without it the WindowManager
                    // insets the window below the status bar, so the
                    // circle showed ~58px lower than the real tap point
                    // (measured 2026-12-10: target (360,800), circle at
                    // ~(360,858); status bar is ~58px tall).
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    x = cursorX - size / 2; y = cursorY - size / 2
                }
                val view = CursorView(this)
                wm.addView(view, params)
                cursorView = view; cursorParams = params
                mouseError = null
            } catch (e: Exception) { mouseError = e.toString() }
            ready.countDown()
        }
        ready.await(1, java.util.concurrent.TimeUnit.SECONDS)
        return cursorView != null
    }

    fun moveMouse(x: Int, y: Int): Boolean {
        val view = cursorView ?: return false
        val params = cursorParams ?: return false
        // Glide smoothly instead of teleporting: step toward the target
        // every 15ms so the user can follow the cursor (150ms total).
        // v0.6.9: wait for the glide to finish before returning, so a
        // screenshot taken right after a move sees the cursor exactly
        // at the target instead of mid-glide (the old async glide made
        // the circle look offset from the real tap / teleporting).
        val fromX = cursorX; val fromY = cursorY
        val steps = 10
        val done = java.util.concurrent.CountDownLatch(1)
        for (i in 1..steps) {
            val sx = fromX + (x - fromX) * i / steps
            val sy = fromY + (y - fromY) * i / steps
            val delay = i * 15L
            mainHandler.postDelayed({
                cursorX = sx; cursorY = sy
                params.x = sx - 24
                params.y = sy - 24
                try {
                    (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, params)
                } catch (e: Exception) { mouseError = e.toString() }
                if (i == steps) done.countDown()
            }, delay)
        }
        done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        cursorX = x; cursorY = y
        return true
    }

    fun clickMouse(): Boolean = tapXY(cursorX.toFloat(), cursorY.toFloat())

    fun hideMouse(): Boolean {
        val view = cursorView ?: return true
        mainHandler.post {
            try {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view)
                cursorView = null; cursorParams = null
            } catch (e: Exception) { mouseError = e.toString() }
        }
        return true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName != null) lastEventPackage = event.packageName.toString()
        // Auto-skip ads: when a "ข้ามโฆษณา" (skip ad) button appears in
        // YouTube or YT Music, click it right away so the video resumes.
        // At most one attempt per second, and only in those two apps.
        if (autoSkipAds && event?.packageName != null &&
            (event.packageName == "com.google.android.youtube" ||
             event.packageName == "com.google.android.apps.youtube.music")
        ) {
            val now = System.currentTimeMillis()
            if (now - lastSkipMs < 1000) return
            val root = rootInActiveWindow ?: return
            for (label in listOf("ข้ามโฆษณา", "ข้าม")) {
                // findNodesByText is a manual walk: the framework search
                // misses nodes this walk finds (see tapText).
                val nodes = findNodesByText(root, label)
                for (node in nodes) {
                    if (node.text?.toString() != label && node.contentDescription?.toString() != label) { node.recycle(); continue }
                    var target: AccessibilityNodeInfo? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        lastSkipMs = now
                        node.recycle()
                        return
                    }
                    node.recycle()
                }
            }
        }
    }

    override fun onInterrupt() {}

    fun launchApp(packageName: String): Boolean {
        // Android 11+ hides most installed packages from getLaunchIntentForPackage
        // unless the app declares QUERY_ALL_PACKAGES (see AndroidManifest).
        // Fall back to an explicit MAIN/LAUNCHER intent if that returns null.
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun tapText(text: String): Boolean {
        val root = rootInActiveWindow ?: run { lastActionDetail = "tap_text: no root"; return false }
        // Manual walk, not the framework search: on Vibes the framework
        // findAccessibilityNodeInfosByText() returns 0 nodes for text
        // that this same walk finds (e.g. the send button).
        val nodes = findNodesByText(root, text)
        val apiNodes = root.findAccessibilityNodeInfosByText(text)
        lastActionDetail = "tap_text: nodes=${nodes.size} api=${apiNodes.size}"
        apiNodes.forEach { it.recycle() }
        for (node in nodes) {
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            if (target != null) {
                val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                lastActionDetail += " perform=$ok"
                if (ok) {
                    node.recycle()
                    return true
                }
                // performAction failed (e.g. Vibes send button): fall through
                // to the tapXY fallback below instead of giving up.
            }
            // Fallback: GenV's Create button has no clickable ancestor.
            // Tap the center of the smallest ancestor that has real bounds.
            var anc: AccessibilityNodeInfo? = node
            while (anc != null) {
                val rect = Rect()
                anc.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.centerY() > 0) {
                    val x = rect.centerX().toFloat(); val y = rect.centerY().toFloat()
                    val g = tapXY(x, y)
                    lastActionDetail += " fallback=(${x.toInt()},${y.toInt()}) gesture=$g"
                    node.recycle()
                    return g
                }
                anc = anc.parent
            }
            node.recycle()
        }
        lastActionDetail += " -> false"
        return false
    }

    /** Manual tree walk matching node text or contentDescription.
     *  The framework's findAccessibilityNodeInfosByText() returns 0
     *  nodes for text this walk finds (seen on Vibes' send button and
     *  other Thai labels), so every text search in this service uses
     *  this walk instead. */
    private fun findNodesByText(root: AccessibilityNodeInfo, query: String, out: MutableList<AccessibilityNodeInfo> = mutableListOf()): List<AccessibilityNodeInfo> {
        val text = root.text?.toString().orEmpty()
        val desc = root.contentDescription?.toString().orEmpty()
        if (text.contains(query) || desc.contains(query)) out.add(root)
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            findNodesByText(child, query, out)
        }
        return out
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: run { lastActionDetail = "type_text: no root"; return false }
        // 1) focused input first, 2) first editable node in the tree.
        // GenV's prompt field does not always report FOCUS_INPUT, so
        // fall back to scanning for an editable node.
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                lastActionDetail = "type_text: set_text focused ok"
                return true
            }
            lastActionDetail = "type_text: set_text focused failed"
        }
        val editable = findEditable(root) ?: run { lastActionDetail = "type_text: no editable node"; return false }
        editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        if (editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            lastActionDetail = "type_text: set_text scanned ok"
            return true
        }
        // Fallback: paste via clipboard. Some apps (e.g. Vibes' animation
        // description field) reject ACTION_SET_TEXT but accept paste.
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Muse", text))
        val pasted = editable.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        lastActionDetail = "type_text: set_text failed, paste=$pasted"
        return pasted
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun tapXY(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /**
     * Fast tap sequence (v0.7.1): dispatch many taps in ONE
     * GestureDescription so the system executes them back-to-back with
     * precise timing, instead of one HTTP round trip (and one dispatch)
     * per tap. The tablet runs the rapid input locally — the first step
     * toward game-level control, where the cloud only sends the plan
     * and the device executes the fast loop. Each tap is one stroke
     * starting at i * intervalMs and lasting tapMs. Returns false when
     * there is nothing to tap or the dispatch is rejected.
     */
    fun tapSequence(points: List<Pair<Float, Float>>, intervalMs: Long, tapMs: Long): Boolean {
        if (points.isEmpty()) return false
        val builder = GestureDescription.Builder()
        for ((i, p) in points.withIndex()) {
            val path = Path().apply { moveTo(p.first, p.second) }
            builder.addStroke(
                GestureDescription.StrokeDescription(path, i * intervalMs, tapMs)
            )
        }
        return dispatchGesture(builder.build(), null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /**
     * Drag-and-hold (for virtual joysticks in games): touch at
     * (x1, y1), drag to (x2, y2) over moveMs, then keep the finger
     * down at (x2, y2) for holdMs before releasing, all in ONE
     * gesture. A plain swipe releases after ~300ms and a long_press
     * never leaves its start point, so neither keeps a joystick
     * deflected; this does, and the character keeps walking for the
     * whole hold.
     *
     * Implementation: two strokes joined with continueStroke
     * (API 26+, which is this app's minSdk). The first stroke has
     * willContinue=true so the finger stays down at the end of the
     * drag; the continuation stroke starts exactly when the first
     * ends (startTime = moveMs) and holds the end point. One long
     * single stroke would not work: the system would spread the
     * drag over the full duration, so the joystick would only reach
     * full deflection at the very end.
     *
     * Blocks until the gesture completes or is cancelled (plus a
     * 2s grace timeout), so the HTTP response / next batch step /
     * screenshot happens after the movement, not mid-hold. Returns
     * true only when the gesture ran to completion.
     */
    fun dragHold(
        x1: Float, y1: Float, x2: Float, y2: Float,
        holdMs: Long = 3000, moveMs: Long = 300
    ): Boolean {
        val move = moveMs.coerceIn(50, 2000)
        val hold = holdMs.coerceIn(0, 15000)
        val dragPath = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val builder = GestureDescription.Builder()
        if (hold == 0L) {
            builder.addStroke(GestureDescription.StrokeDescription(dragPath, 0, move))
        } else {
            val dragStroke = GestureDescription.StrokeDescription(dragPath, 0, move, true)
            val holdPath = Path().apply {
                moveTo(x2, y2)
                lineTo(x2, y2)
            }
            builder.addStroke(dragStroke)
            builder.addStroke(dragStroke.continueStroke(holdPath, move, hold, false))
        }
        val done = java.util.concurrent.CountDownLatch(1)
        var completed = false
        val dispatched = dispatchGesture(
            builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed = true
                    done.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    completed = false
                    done.countDown()
                }
            },
            mainHandler
        )
        if (!dispatched) return false
        done.await(move + hold + 2000, java.util.concurrent.TimeUnit.MILLISECONDS)
        return completed
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun lockScreen(): Boolean = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    fun powerDialog(): Boolean = performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)

    // Clipboard (no permission needed). Reading only works while this app
    // is in the foreground: Android 10+ blocks background clipboard reads
    // (returns null), even for a foreground service. So clipboardGet first
    // tries a direct read; if that returns null and bringFront is true, it
    // briefly brings this app's MainActivity to the front, reads, then
    // goes back. That interrupts whatever app is on screen (e.g. pauses
    // YouTube), so callers must only pass bringFront=true when the user
    // is not in the middle of playback.
    fun clipboardGet(bringFront: Boolean = false): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val direct = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        if (direct != null || !bringFront) return direct
        return try {
            val intent = android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(intent)
            Thread.sleep(700)
            val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            performGlobalAction(GLOBAL_ACTION_BACK)
            clip
        } catch (e: Exception) {
            null
        }
    }

    fun clipboardSet(text: String): Boolean {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Muse", text))
        return true
    }

    /** Battery percent, or -1 if unknown. */
    fun batteryPct(): Int {
        val intent = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?: return -1
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return -1
        return (level * 100 / scale)
    }

    /** Screen brightness 0-255, or -1 if unknown. Read-only; changing it
     *  needs the WRITE_SETTINGS grant, which is a separate step. */
    fun brightness(): Int = try {
        android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS)
    } catch (e: Exception) {
        -1
    }

    fun memoryInfo(): android.app.ActivityManager.MemoryInfo {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        return android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    }

    var lastBoost: org.json.JSONObject? = null

    /** Boost: kill background processes of installed apps to free RAM for
     *  the app in use. v0.5.3 tried killing by process importance, but on
     *  this phone getRunningAppProcesses reports nothing killable (0 killed
     *  twice), so this version enumerates installed packages instead and
     *  kills each one's background processes directly. The OS itself
     *  protects apps with a foreground service (e.g. music playback), and
     *  we additionally skip this bridge, the foreground app, the Muse app,
     *  the Tailscale VPN link, the launcher, and system packages.
     *  Needs KILL_BACKGROUND_PROCESSES (normal permission). */
    fun boost(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val before = memoryInfo()
        val skip = setOf(
            packageName,
            lastEventPackage,
            "android",
            "com.facebook.aura",
            "com.tailscale.ipn",
            "com.transsion.hilauncher"
        )
        var cleaned = 0
        for (info in packageManager.getInstalledPackages(0)) {
            val pkg = info.packageName
            if (pkg in skip) continue
            if (pkg.startsWith("com.android.")) continue
            am.killBackgroundProcesses(pkg)
            cleaned++
        }
        Thread.sleep(2000)
        val after = memoryInfo()
        lastBoost = org.json.JSONObject().apply {
            put("cleaned", cleaned)
            put("mem_before_mb", before.availMem / 1024 / 1024)
            put("mem_after_mb", after.availMem / 1024 / 1024)
            put("mem_total_mb", after.totalMem / 1024 / 1024)
            put("low_memory", after.lowMemory)
        }
        return true
    }

    // Media volume. FLAG_SHOW_UI shows the system volume panel on the phone.
    private fun audioManager(): android.media.AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager

    fun volumeUp(): Boolean {
        audioManager().adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
        return true
    }

    fun volumeDown(): Boolean {
        audioManager().adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
        return true
    }

    fun volumeSet(level: Int, fadeMsPerLevel: Long = 150): Boolean {
        val am = audioManager()
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val target = level.coerceIn(0, max)
        val from = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        // Ramp one level at a time instead of jumping straight to the target,
        // so a big change (e.g. 6 -> 11) rises smoothly instead of suddenly
        // getting loud. fadeMsPerLevel=0 means jump instantly.
        val stepMs = if (fadeMsPerLevel > 0) fadeMsPerLevel else 0L
        var cur = from
        while (cur != target) {
            cur += if (target > cur) 1 else -1
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, cur, 0)
            if (stepMs > 0) Thread.sleep(stepMs)
        }
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, android.media.AudioManager.FLAG_SHOW_UI)
        return true
    }

    fun musicVolume(): Int = audioManager().getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
    fun musicVolumeMax(): Int = audioManager().getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)

    /** Fast swipe (fling) for scrolling long lists: same stroke, short duration. */
    fun fling(x1: Float, y1: Float, x2: Float, y2: Float): Boolean = swipe(x1, y1, x2, y2, 100)

    /** Scroll via the node's own scroll action (ACTION_SCROLL_FORWARD /
     *  BACKWARD). The HiOS Settings app ignores dispatchGesture swipes
     *  (list does not move, brightness slider does not drag), so this
     *  node-based scroll is the way to move inside Settings.
     *  v0.6.1: try EVERY scrollable node, biggest first — the first one
     *  in a depth-first walk is a small inner container that cannot
     *  scroll, while the main list is the biggest scrollable. */
    fun scroll(direction: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectScrollable(root, nodes)
        val action = if (direction == "backward") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        nodes.sortByDescending { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            r.width() * r.height()
        }
        for (node in nodes) {
            if (node.performAction(action)) return true
        }
        return false
    }

    private fun collectScrollable(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        if (node.isScrollable) out.add(node)
        for (i in 0 until node.childCount) {
            collectScrollable(node.getChild(i), out)
        }
    }

    /** Long press: a zero-distance swipe held for 700ms. */
    fun longPress(x: Float, y: Float): Boolean = swipe(x, y, x, y, 700)

    /** Two-finger pinch: fingers move apart (out=true, zoom in) or
     *  together (out=false, zoom out) around (x, y). */
    fun pinch(out: Boolean, x: Float, y: Float): Boolean {
        val near = 50f
        val far = 170f
        val p1 = Path().apply {
            if (out) { moveTo(x - near, y); lineTo(x - far, y) }
            else { moveTo(x - far, y); lineTo(x - near, y) }
        }
        val p2 = Path().apply {
            if (out) { moveTo(x + near, y); lineTo(x + far, y) }
            else { moveTo(x + far, y); lineTo(x + near, y) }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 300))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, 300))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** Set screen brightness 0-255. Needs the WRITE_SETTINGS grant
     *  (button 8 in the app opens that screen); returns false when
     *  the grant is missing. */
    fun setBrightness(level: Int): Boolean {
        if (!android.provider.Settings.System.canWrite(this)) return false
        return try {
            android.provider.Settings.System.putInt(
                contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
                level.coerceIn(0, 255)
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Flashlight on/off. Needs the CAMERA runtime permission
     *  (button 9 in the app). */
    fun flashlight(on: Boolean): Boolean {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val id = cm.cameraIdList.firstOrNull() ?: return false
            cm.setTorchMode(id, on)
            flashlightOn = on
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Poll the UI tree until text appears, or timeout (max 60s). Useful for
     *  waiting out ads or a video finishing instead of guessing sleep times. */
    fun waitForText(text: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(0, 60000)
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null) {
                val nodes = findNodesByText(root, text)
                val found = nodes.isNotEmpty()
                if (found) return true
            }
            Thread.sleep(300)
        }
        return false
    }

    fun dumpUi(maxChars: Int = 4000): String {
        val root = rootInActiveWindow ?: return ""
        val out = StringBuilder()
        collectText(root, out, 0)
        val s = out.toString()
        return if (s.length > maxChars) s.substring(0, maxChars) else s
    }

    private fun collectText(node: AccessibilityNodeInfo?, out: StringBuilder, depth: Int) {
        if (node == null || depth > 12) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val label = text.ifEmpty { desc }
        // Show every tappable/editable/checkable node even when it has no
        // text (e.g. GenV's policy checkbox), with class, bounds and state,
        // so Muse knows exactly what can be pressed and where.
        if (label.isNotBlank() || node.isEditable || node.isClickable || node.isCheckable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
            out.append("  ".repeat(depth)).append(label.ifEmpty { "<$cls>" })
            out.append(" @${rect.centerX()},${rect.centerY()} ${rect.width()}x${rect.height()}")
            if (node.isClickable) out.append(" [tap]")
            if (node.isEditable) out.append(" [edit]")
            if (node.isCheckable) out.append(if (node.isChecked) " [checked]" else " [unchecked]")
            out.append("\n")
        }
        for (i in 0 until node.childCount) {
            collectText(node.getChild(i), out, depth + 1)
        }
    }
}
