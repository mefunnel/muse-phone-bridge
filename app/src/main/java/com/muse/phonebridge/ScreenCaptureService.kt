package com.muse.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager

/**
 * v0.2: real screenshots via MediaProjection.
 * MainActivity asks the user once (system screen-capture consent),
 * then this foreground service keeps a VirtualDisplay + ImageReader
 * running and always holds the latest frame as lastBitmap.
 * CommandServer serves it at GET /screenshot (PNG).
 */
class ScreenCaptureService : Service() {

    companion object {
        @Volatile var instance: ScreenCaptureService? = null
        @Volatile var lastBitmap: Bitmap? = null
        @Volatile var lastError: String? = null

        var resultCode: Int = 0
        var resultData: Intent? = null
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForegroundNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = resultCode.takeIf { it != 0 }
            ?: intent?.getIntExtra("resultCode", 0) ?: 0
        val data = resultData ?: intent?.getParcelableExtra<Intent>("resultData")
        if (code != 0 && data != null) {
            resultCode = code; resultData = data
            startCapture(code, data)
        } else {
            lastError = "no capture token: resultCode=$code data=$data"
        }
        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "bridge_capture"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Screen capture", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("MusePhoneBridge screen capture")
            .setContentText("Muse can see the phone screen")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(2, notification)
    }

    private fun startCapture(code: Int, data: Intent) {
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val dpi = metrics.densityDpi

            bgThread = HandlerThread("capture").apply { start() }
            val handler = Handler(bgThread!!.looper)

            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(code, data)
            // Android 14 requires a callback registered before capture starts.
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    lastError = "projection stopped by system"
                }
            }, handler)
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader?.setOnImageAvailableListener({ reader ->
                try {
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride
                    val rowPadding = rowStride - pixelStride * width
                    val bmp = Bitmap.createBitmap(
                        width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888
                    )
                    bmp.copyPixelsFromBuffer(buffer)
                    lastBitmap = if (bmp.width != width) {
                        Bitmap.createBitmap(bmp, 0, 0, width, height)
                    } else bmp
                    image.close()
                } catch (e: Exception) {
                    lastError = e.toString()
                    Log.e("Bridge", "capture frame failed", e)
                }
            }, handler)

            virtualDisplay = projection?.createVirtualDisplay(
                "MuseBridgeCapture", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, handler
            )
            lastError = null
        } catch (e: Exception) {
            lastError = e.toString()
            Log.e("Bridge", "startCapture failed", e)
        }
    }

    override fun onDestroy() {
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        bgThread?.quitSafely()
        instance = null
        super.onDestroy()
    }
}
