package com.muse.phonebridge

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

/**
 * Tiny HTTP server on port 8080.
 * Reach it only over the private Tailscale network (100.x) or the
 * phone's own Wi-Fi LAN address. Every request must carry the token
 * shown in MainActivity as header X-Bridge-Token.
 *
 * POST /command  {"action":"launch|tap_text|type_text|tap_xy|swipe|back|home|ui",
 *                 "package":"com.ainate.ai.video.generate",
 *                 "text":"Generate", "x":540, "y":1200, "x2":540, "y2":400}
 * GET  /status   {"ok":true,"service":true,"package":"..."}
 * GET  /ui       {"ok":true,"ui":"...visible text..."}
 */
class CommandServer(private val token: String) : NanoHTTPD(8080) {

    override fun serve(session: IHTTPSession): Response {
        if (session.headers["x-bridge-token"] != token) {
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
                    })
                }
                session.method == Method.GET && session.uri == "/screenshot" -> {
                    val bmp = ScreenCaptureService.lastBitmap
                        ?: return json(503, JSONObject().put("ok", false).put("error", "no frame yet: allow screen capture in the app first"))
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    val bytes = out.toByteArray()
                    newFixedLengthResponse(
                        Response.Status.OK, "image/png",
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
                session.method == Method.POST && session.uri == "/command" -> {
                    val body = HashMap<String, String>()
                    session.parseBody(body)
                    val req = JSONObject(body["postData"] ?: "{}")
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

    private fun runCommand(req: JSONObject): JSONObject {
        val svc = BridgeAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error", "accessibility service not on")
        val action = req.optString("action")
        val ok = when (action) {
            "launch" -> svc.launchApp(req.optString("package"))
            "tap_text" -> svc.tapText(req.optString("text"))
            "type_text" -> svc.typeText(req.optString("text"))
            "tap_xy" -> svc.tapXY(req.optDouble("x").toFloat(), req.optDouble("y").toFloat())
            "swipe" -> svc.swipe(
                req.optDouble("x").toFloat(), req.optDouble("y").toFloat(),
                req.optDouble("x2").toFloat(), req.optDouble("y2").toFloat()
            )
            "back" -> svc.back()
            "home" -> svc.home()
            "mouse_show" -> svc.showMouse()
            "mouse_move" -> svc.moveMouse(req.optInt("x", 360), req.optInt("y", 800))
            "mouse_click" -> svc.clickMouse()
            "mouse_hide" -> svc.hideMouse()
            "ui" -> true
            else -> return JSONObject().put("ok", false).put("error", "unknown action: $action")
        }
        return JSONObject().apply {
            put("ok", ok)
            put("action", action)
            if (action == "ui") put("ui", svc.dumpUi())
            put("package", BridgeAccessibilityService.lastEventPackage ?: JSONObject.NULL)
        }
    }

    private fun json(code: Int, obj: JSONObject): Response =
        newFixedLengthResponse(Response.Status.lookup(code), "application/json", obj.toString())
}
