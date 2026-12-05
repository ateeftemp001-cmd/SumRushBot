package com.ateef.archerybot

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt

class ArcheryCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val POLL_INTERVAL_MS = 20L
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var isProcessing = false
    private var screenW = 1080
    private var screenH = 2400

    // Cached wind & distance values (updated ~6 times/sec while target tracking runs every 20ms)
    private var windSpeed = 0f
    private var windDirX = 0f
    private var windDirY = 0f
    private var windLabel = "Calm"
    private var distanceMeters = 30f
    private var isMovingTarget = false
    private var lastOcrTime = 0L

    // Moving target velocity tracking
    private var prevGoldX = -1f
    private var prevGoldTime = 0L
    private var smoothTargetVx = 0f

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!ArcheryAccessibilityService.isScanningActive) return
            grabLatestFrame()
            workerHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("ArcheryAimWorker").apply { start() }
        workerHandler = Handler(workerThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startNotification()

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (code == Activity.RESULT_OK && data != null) {
            workerHandler.removeCallbacks(pollRunnable)
            virtualDisplay?.release()
            imageReader?.close()
            mediaProjection?.stop()

            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(code, data)
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    ArcheryAccessibilityService.isScanningActive = false
                    workerHandler.removeCallbacks(pollRunnable)
                    ArcheryAccessibilityService.instance?.hideAimTarget()
                    stopSelf()
                }
            }, workerHandler)
            ArcheryAccessibilityService.isScanningActive = true
            setupVirtualDisplay()
        }
        return START_NOT_STICKY
    }

    private fun startNotification() {
        val channelId = "archery_aim_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Archery Aim Ring", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Archery Blue Aim Ring Active")
            .setContentText("Tracking Gold bullseye + Wind drift")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(102, notification)
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun copyFullBitmap(image: Image, w: Int, h: Int): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val paddedW = rowStride / pixelStride

        val bmp = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        bmp.copyPixelsFromBuffer(buffer)

        return if (paddedW == w) {
            bmp
        } else {
            val trimmed = Bitmap.createBitmap(bmp, 0, 0, w, h)
            bmp.recycle()
            trimmed
        }
    }

    private fun setupVirtualDisplay() {
        val (w, h) = getRealScreenSize()
        screenW = w
        screenH = h
        val dpi = resources.displayMetrics.densityDpi

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ArcheryDisplay", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, workerHandler
        )

        imageReader?.setOnImageAvailableListener({
            grabLatestFrame()
        }, workerHandler)

        workerHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private data class GoldResult(val cx: Float, val cy: Float, val radius: Float)

    /**
     * Locates the Gold bullseye center and apparent radius (handles both unzoomed & zoomed bow states).
     */
    private fun findGoldBullseye(bmp: Bitmap, w: Int, h: Int): GoldResult? {
        val x0 = (w * 0.12f).toInt()
        val x1 = (w * 0.88f).toInt()
        val y0 = (h * 0.34f).toInt()
        val y1 = (h * 0.60f).toInt()

        var sumX = 0L
        var sumY = 0L
        var count = 0

        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                // Bright Gold bullseye color (#FACC15 / #F59E0B)
                if (r > 215 && g in 165..235 && b < 105 && (r - b) > 125) {
                    sumX += x
                    sumY += y
                    count++
                }
            }
        }

        if (count < 16) return null
        val cx = sumX.toFloat() / count
        val cy = sumY.toFloat() / count
        // Area of sampled circle = count * 4 px^2 -> r = sqrt(Area / pi)
        val radius = sqrt((count * 4.0) / Math.PI).toFloat().coerceIn(12f, 45f)
        return GoldResult(cx, cy, radius)
    }

    private fun readWindAndDistance(bmp: Bitmap, w: Int, h: Int) {
        // 1. Top Wind Card (x: 33%..67%, y: 9.5%..18.5%)
        val wx = (w * 0.33f).toInt()
        val wy = (h * 0.095f).toInt()
        val ww = (w * 0.34f).toInt()
        val wh = (h * 0.090f).toInt()
        val windBmp = Bitmap.createBitmap(bmp, wx, wy, ww, wh)

        // 2. Bottom Distance Bar (x: 24%..76%, y: 92.5%..97.5%)
        val dx = (w * 0.24f).toInt()
        val dy = (h * 0.925f).toInt()
        val dw = (w * 0.52f).toInt()
        val dh = (h * 0.050f).toInt()
        val distBmp = Bitmap.createBitmap(bmp, dx, dy, dw, dh)

        try {
            val windText = Tasks.await(recognizer.process(InputImage.fromBitmap(windBmp, 0))).text.uppercase()
            val distText = Tasks.await(recognizer.process(InputImage.fromBitmap(distBmp, 0))).text.lowercase()

            if ("CALM" in windText || "NO WIND" in windText) {
                windSpeed = 0f
                windDirX = 0f
                windDirY = 0f
                windLabel = "Calm"
            } else {
                val spMatch = Regex("(\\d+(?:\\.\\d+)?)\\s*M/S").find(windText)
                val parsedSpeed = spMatch?.groupValues?.get(1)?.toFloatOrNull()
                if (parsedSpeed != null) {
                    windSpeed = parsedSpeed
                }

                var ux = 0f
                var uy = 0f
                if ("RIGHT" in windText) ux += 1f
                if ("LEFT" in windText) ux -= 1f
                if ("DOWN" in windText) uy += 1f
                if ("UP" in windText) uy -= 1f

                val mag = hypot(ux, uy)
                if (mag > 0f) {
                    windDirX = ux / mag
                    windDirY = uy / mag
                    val dirTag = listOfNotNull(
                        if (uy < 0) "UP" else if (uy > 0) "DOWN" else null,
                        if (ux < 0) "LEFT" else if (ux > 0) "RIGHT" else null
                    ).joinToString("+")
                    windLabel = "${windSpeed}m/s $dirTag"
                }
            }

            val mMatch = Regex("(\\d{2})\\s*m\\b").find(distText)
            val parsedDist = mMatch?.groupValues?.get(1)?.toFloatOrNull()
            if (parsedDist != null && parsedDist in 20f..60f) {
                distanceMeters = parsedDist
            }
            isMovingTarget = ("moving" in distText) || ("moves" in distText) || (distanceMeters >= 42f)
        } catch (_: Exception) {
        } finally {
            windBmp.recycle()
            distBmp.recycle()
        }
    }

    private fun grabLatestFrame() {
        val reader = imageReader ?: return
        if (!ArcheryAccessibilityService.isScanningActive || isProcessing) return

        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        isProcessing = true
        val now = System.currentTimeMillis()

        try {
            val bmp = copyFullBitmap(image, screenW, screenH)
            image.close()
            if (bmp == null) return

            val service = ArcheryAccessibilityService.instance
            if (service == null) {
                bmp.recycle()
                return
            }

            val gold = findGoldBullseye(bmp, screenW, screenH)
            if (gold == null) {
                prevGoldX = -1f
                smoothTargetVx = 0f
                bmp.recycle()
                service.hideAimTarget()
                return
            }

            // Refresh Wind & Distance OCR every 150ms (keeps frame loop at ~20ms)
            if (now - lastOcrTime >= 150L) {
                lastOcrTime = now
                readWindAndDistance(bmp, screenW, screenH)
            }
            bmp.recycle()

            // Track moving target horizontal speed (42m & 45m stages)
            if (prevGoldX >= 0f && now > prevGoldTime) {
                val dt = (now - prevGoldTime) / 1000f
                if (dt in 0.01f..0.25f) {
                    val instantVx = (gold.cx - prevGoldX) / dt
                    smoothTargetVx = smoothTargetVx * 0.65f + instantVx * 0.35f
                }
            }
            prevGoldX = gold.cx
            prevGoldTime = now

            // Zoom factor: unzoomed bullseye radius at 30m is ~16px; zoomed-in draw is ~30px
            val baseRadiusAtDist = 16.5f * (30f / distanceMeters)
            val zoomScale = (gold.radius / baseRadiusAtDist).coerceIn(1.0f, 2.1f)

            // Calibrated wind deflection in screen pixels (aim opposite to wind vector)
            val driftPx = 0.0285f * screenW * windSpeed * (distanceMeters / 30f).pow(1.25f) * zoomScale
            val flightTime = if (isMovingTarget) 0.34f * (distanceMeters / 30f) else 0f
            val leadX = if (isMovingTarget) smoothTargetVx * flightTime else 0f

            val aimX = (gold.cx - windDirX * driftPx + leadX).coerceIn(screenW * 0.08f, screenW * 0.92f)
            val aimY = (gold.cy - windDirY * driftPx).coerceIn(screenH * 0.22f, screenH * 0.72f)

            val status = "⠿ ${distanceMeters.toInt()}m | $windLabel"
            service.updateAimTarget(status, aimX, aimY)
        } catch (_: Exception) {
            try { image.close() } catch (_: Exception) {}
        } finally {
            isProcessing = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ArcheryAccessibilityService.isScanningActive = false
        workerHandler.removeCallbacks(pollRunnable)
        virtualDisplay?.release()
        mediaProjection?.stop()
        workerThread.quitSafely()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
