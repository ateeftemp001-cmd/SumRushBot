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
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt

class ArcheryCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val POLL_INTERVAL_MS = 16L   // 60 FPS (60 position updates/sec)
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

    private var windSpeed = 0f
    private var windDirX = 0f
    private var windDirY = 0f
    private var windLabel = "Calm"
    private var distanceMeters = 30f
    private var isMovingTarget = false
    private var lastOcrTime = 0L

    // 2D moving target velocity tracking
    private var prevGoldX = -1f
    private var prevGoldY = -1f
    private var prevGoldTime = 0L
    private var smoothVx = 0f
    private var smoothVy = 0f

    // Live FPS measurement
    private var fpsCounter = 0
    private var fpsWindowStart = 0L
    private var measuredFps = 60

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!ArcheryAccessibilityService.isScanningActive) return
            grabLatestFrame()
            workerHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("Archery60FpsWorker", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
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
            fpsWindowStart = System.currentTimeMillis()
            setupVirtualDisplay()
        }
        return START_NOT_STICKY
    }

    private fun startNotification() {
        val channelId = "archery_aim_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Archery 60FPS Guide Target", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Archery 60FPS Guide Target Active")
            .setContentText("Real target = Guide target | Opposite-wind offset")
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

    /**
     * Fast horizontal band copy (only copies needed Y rows instead of full screen)
     * so frame capture stays <3ms and hits 60 FPS effortlessly.
     */
    private fun copyStripBitmap(image: Image, w: Int, topY: Int, stripH: Int): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val paddedW = rowStride / pixelStride

        val startOffset = topY * rowStride
        if (startOffset < 0 || startOffset >= buffer.capacity()) return null

        val availableBytes = buffer.capacity() - startOffset
        val safeRows = minOf(stripH, availableBytes / rowStride)
        if (safeRows <= 4) return null

        val stripBmp = Bitmap.createBitmap(paddedW, safeRows, Bitmap.Config.ARGB_8888)
        buffer.position(startOffset)
        stripBmp.copyPixelsFromBuffer(buffer)

        return if (paddedW == w) {
            stripBmp
        } else {
            val trimmed = Bitmap.createBitmap(stripBmp, 0, 0, w, safeRows)
            stripBmp.recycle()
            trimmed
        }
    }

    private fun setupVirtualDisplay() {
        val (w, h) = getRealScreenSize()
        screenW = w
        screenH = h
        val dpi = resources.displayMetrics.densityDpi

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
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

    private data class TargetMetrics(
        val cx: Float,
        val cy: Float,
        val goldRadius: Float,
        val outerRadius: Float
    )

    /**
     * Detects the Gold bullseye center AND measures the outer target board radius
     * so Guide Target size matches Real Target size 1:1.
     */
    private fun findTargetMetrics(stripBmp: Bitmap, w: Int, stripTopY: Int): TargetMetrics? {
        val x0 = (w * 0.08f).toInt()
        val x1 = (w * 0.92f).toInt()
        val y0 = 0
        val y1 = stripBmp.height

        var sumX = 0L
        var sumY = 0L
        var count = 0

        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val p = stripBmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r > 210 && g in 160..235 && b < 110 && (r - b) > 120) {
                    sumX += x
                    sumY += y
                    count++
                }
            }
        }

        if (count < 14) return null
        val localCx = sumX.toFloat() / count
        val localCy = sumY.toFloat() / count
        val goldRadius = sqrt((count * 4.0) / Math.PI).toFloat().coerceIn(10f, 48f)

        // Measure real outer target radius by scanning outward radially until neutral green/sky background
        val cxInt = localCx.toInt().coerceIn(1, stripBmp.width - 2)
        val cyInt = localCy.toInt().coerceIn(1, stripBmp.height - 2)
        val maxSearch = (goldRadius * 6.0f).toInt()
        val minSearch = (goldRadius * 2.2f).toInt()

        fun scanEdge(dx: Int, dy: Int): Int {
            var lastTargetStep = (goldRadius * 4.2f).toInt()
            for (step in minSearch..maxSearch step 2) {
                val sx = cxInt + dx * step
                val sy = cyInt + dy * step
                if (sx !in 0 until stripBmp.width || sy !in 0 until stripBmp.height) break
                val p = stripBmp.getPixel(sx, sy)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                // Target rings are White (all >205), Black (all <75), Blue (b > r+35), or Red (r > g+45)
                val isWhiteRing = r > 205 && g > 205 && b > 205
                val isBlackRing = r < 75 && g < 75 && b < 75
                val isBlueRing = b > r + 35 && b > 110
                val isRedRing = r > g + 45 && r > 120
                if (isWhiteRing || isBlackRing || isBlueRing || isRedRing) {
                    lastTargetStep = step
                } else if (step > lastTargetStep + 6) {
                    break
                }
            }
            return lastTargetStep
        }

        val rLeft = scanEdge(-1, 0)
        val rRight = scanEdge(1, 0)
        val measuredOuter = ((rLeft + rRight) / 2f)
            .coerceIn(goldRadius * 3.5f, goldRadius * 5.2f)

        return TargetMetrics(
            cx = localCx,
            cy = stripTopY + localCy,
            goldRadius = goldRadius,
            outerRadius = measuredOuter
        )
    }

    /**
     * Fallback wind direction vector from the wind arrow indicator pixels inside the top wind card
     * in case OCR misses directional arrows/words.
     */
    private fun detectWindArrowFromPixels(windBmp: Bitmap): Pair<Float, Float>? {
        val cx = windBmp.width / 2f
        val cy = windBmp.height * 0.45f
        var sumDx = 0f
        var sumDy = 0f
        var hits = 0

        for (y in 4 until windBmp.height - 4 step 2) {
            for (x in 4 until windBmp.width - 4 step 2) {
                val p = windBmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                // Cyan / blue / orange wind arrow indicator inside the wind dial
                val isCyanArrow = b > 180 && g > 130 && r < 110
                val isOrangeArrow = r > 210 && g in 90..175 && b < 80
                if (isCyanArrow || isOrangeArrow) {
                    sumDx += (x - cx)
                    sumDy += (y - cy)
                    hits++
                }
            }
        }
        if (hits < 8) return null
        val mag = hypot(sumDx, sumDy)
        return if (mag > 1f) (sumDx / mag) to (sumDy / mag) else null
    }

    private fun readWindAndDistance(windBmp: Bitmap, distBmp: Bitmap) {
        try {
            val windText = Tasks.await(recognizer.process(InputImage.fromBitmap(windBmp, 0))).text.uppercase()
            val distText = Tasks.await(recognizer.process(InputImage.fromBitmap(distBmp, 0))).text.lowercase()

            if ("CALM" in windText || "NO WIND" in windText || "0.0" in windText) {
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
                if ("RIGHT" in windText || "→" in windText || ">" in windText) ux += 1f
                if ("LEFT" in windText || "←" in windText || "<" in windText) ux -= 1f
                if ("DOWN" in windText || "↓" in windText) uy += 1f
                if ("UP" in windText || "↑" in windText) uy -= 1f

                val mag = hypot(ux, uy)
                if (mag > 0f) {
                    windDirX = ux / mag
                    windDirY = uy / mag
                } else if (windSpeed > 0f) {
                    val arrowVec = detectWindArrowFromPixels(windBmp)
                    if (arrowVec != null) {
                        windDirX = arrowVec.first
                        windDirY = arrowVec.second
                    }
                }

                if (windSpeed > 0f && hypot(windDirX, windDirY) > 0f) {
                    // Show opposite-side guide shift direction clearly
                    val oppTag = listOfNotNull(
                        if (-windDirY < -0.35f) "↑" else if (-windDirY > 0.35f) "↓" else null,
                        if (-windDirX < -0.35f) "←" else if (-windDirX > 0.35f) "→" else null
                    ).joinToString("")
                    windLabel = "${windSpeed}m/s $oppTag"
                } else if (windSpeed == 0f) {
                    windLabel = "Calm"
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
            // 1. Copy ONLY the target band (24%..66% height) for true 60 FPS (<3ms copy)
            val targetTopY = (screenH * 0.24f).toInt()
            val targetStripH = (screenH * 0.42f).toInt()
            val targetStrip = copyStripBitmap(image, screenW, targetTopY, targetStripH)

            // 2. Copy tiny wind + distance strips every 120ms before closing Image
            val needOcr = (now - lastOcrTime >= 120L)
            var windStrip: Bitmap? = null
            var distStrip: Bitmap? = null
            if (needOcr) {
                val rawWind = copyStripBitmap(image, screenW, (screenH * 0.085f).toInt(), (screenH * 0.105f).toInt())
                val rawDist = copyStripBitmap(image, screenW, (screenH * 0.920f).toInt(), (screenH * 0.058f).toInt())
                if (rawWind != null) {
                    windStrip = Bitmap.createBitmap(rawWind, (screenW * 0.30f).toInt(), 0, (screenW * 0.40f).toInt(), rawWind.height)
                    rawWind.recycle()
                }
                if (rawDist != null) {
                    distStrip = Bitmap.createBitmap(rawDist, (screenW * 0.22f).toInt(), 0, (screenW * 0.56f).toInt(), rawDist.height)
                    rawDist.recycle()
                }
            }
            image.close()

            // Update live FPS counter
            fpsCounter++
            if (now - fpsWindowStart >= 1000L) {
                measuredFps = fpsCounter.coerceIn(1, 60)
                fpsCounter = 0
                fpsWindowStart = now
            }

            val service = ArcheryAccessibilityService.instance
            if (service == null || targetStrip == null) {
                targetStrip?.recycle()
                windStrip?.recycle()
                distStrip?.recycle()
                return
            }

            val target = findTargetMetrics(targetStrip, screenW, targetTopY)
            targetStrip.recycle()

            if (target == null) {
                prevGoldX = -1f
                prevGoldY = -1f
                smoothVx = 0f
                smoothVy = 0f
                windStrip?.recycle()
                distStrip?.recycle()
                service.hideAimTarget()
                return
            }

            if (needOcr && windStrip != null && distStrip != null) {
                lastOcrTime = now
                readWindAndDistance(windStrip, distStrip)
            } else {
                windStrip?.recycle()
                distStrip?.recycle()
            }

            // 2D moving target velocity + instant edge-bounce flip
            if (prevGoldX >= 0f && prevGoldY >= 0f && now > prevGoldTime) {
                val dt = (now - prevGoldTime) / 1000f
                if (dt in 0.008f..0.25f) {
                    val instVx = (target.cx - prevGoldX) / dt
                    val instVy = (target.cy - prevGoldY) / dt

                    smoothVx = if (smoothVx != 0f && instVx * smoothVx < 0f && abs(instVx) > 20f) {
                        instVx
                    } else {
                        smoothVx * 0.50f + instVx * 0.50f
                    }

                    smoothVy = if (smoothVy != 0f && instVy * smoothVy < 0f && abs(instVy) > 20f) {
                        instVy
                    } else {
                        smoothVy * 0.50f + instVy * 0.50f
                    }
                }
            }
            prevGoldX = target.cx
            prevGoldY = target.cy
            prevGoldTime = now

            // Zoom factor + exact opposite-side wind displacement
            val baseRadiusAtDist = 16.5f * (30f / distanceMeters)
            val zoomScale = (target.goldRadius / baseRadiusAtDist).coerceIn(1.0f, 2.2f)

            val driftPx = 0.0285f * screenW * windSpeed * (distanceMeters / 30f).pow(1.25f) * zoomScale
            val targetSpeed = hypot(smoothVx, smoothVy)
            val movingActive = isMovingTarget || targetSpeed > 28f

            val flightTime = if (movingActive) 0.34f * (distanceMeters / 30f) else 0f
            val leadX = if (movingActive) smoothVx * flightTime else 0f
            val leadY = if (movingActive) smoothVy * flightTime else 0f

            // Opposite to wind: wind LEFT (-X) -> guide circle moves RIGHT (+X)
            val aimX = (target.cx - windDirX * driftPx + leadX).coerceIn(screenW * 0.06f, screenW * 0.94f)
            val aimY = (target.cy - windDirY * driftPx + leadY).coerceIn(screenH * 0.20f, screenH * 0.74f)

            val status = "⠿ ${measuredFps}fps | ${distanceMeters.toInt()}m | $windLabel"
            service.updateAimTarget(status, aimX, aimY, target.outerRadius)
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
