package com.ateef.kingoftablebot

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
import kotlin.math.abs

class TableCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val POLL_INTERVAL_MS = 16L   // 60 FPS
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler

    private var isProcessing = false
    private var screenW = 1080
    private var screenH = 2400

    private var prevBallX = -1f
    private var prevBallY = -1f
    private var prevBallTime = 0L
    private var smoothVx = 0f
    private var smoothVy = 0f

    private var fpsCounter = 0
    private var fpsWindowStart = 0L
    private var measuredFps = 60

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!TableAccessibilityService.isScanningActive) return
            grabLatestFrame()
            workerHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("KingOfTable60Fps", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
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
                    TableAccessibilityService.isScanningActive = false
                    workerHandler.removeCallbacks(pollRunnable)
                    TableAccessibilityService.instance?.clearPrediction()
                    stopSelf()
                }
            }, workerHandler)
            TableAccessibilityService.isScanningActive = true
            fpsWindowStart = System.currentTimeMillis()
            setupVirtualDisplay()
        }
        return START_NOT_STICKY
    }

    private fun startNotification() {
        val channelId = "king_table_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "King of Table 60FPS", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("King of the Table 60FPS Active")
            .setContentText("Tracking ball landing & open-corner slice")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(104, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(104, notification)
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
            "KingOfTableDisplay", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, workerHandler
        )

        imageReader?.setOnImageAvailableListener({
            grabLatestFrame()
        }, workerHandler)

        workerHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    /**
     * Finds the bright white ping-pong ball while ignoring the horizontal white net line (~45% H)
     * and white table side borders.
     */
    private fun findBall(stripBmp: Bitmap, stripTopY: Int): Pair<Float, Float>? {
        val yStart = ((screenH * 0.25f).toInt() - stripTopY).coerceIn(4, stripBmp.height - 5)
        val yEnd = ((screenH * 0.68f).toInt() - stripTopY).coerceIn(yStart + 1, stripBmp.height - 4)
        val xStart = (screenW * 0.08f).toInt()
        val xEnd = (screenW * 0.92f).toInt()
        val netY = screenH * 0.452f

        var bestX = -1f
        var bestY = -1f
        var bestCompactness = 0

        for (y in yStart until yEnd step 3) {
            val screenY = stripTopY + y
            if (abs(screenY - netY) < screenH * 0.008f) continue

            for (x in xStart until xEnd step 3) {
                val p = stripBmp.getPixel(x, y)
                if (Color.red(p) > 228 && Color.green(p) > 228 && Color.blue(p) > 228) {
                    // Verify compact circular ball cluster vs long thin table border lines
                    var coreWhite = 0
                    for (dy in -4..4 step 4) {
                        for (dx in -4..4 step 4) {
                            val np = stripBmp.getPixel(x + dx, y + dy)
                            if (Color.red(np) > 220 && Color.green(np) > 220 && Color.blue(np) > 220) {
                                coreWhite++
                            }
                        }
                    }
                    if (coreWhite < 5) continue

                    // Check outer ring (radius ~14px) is NOT white (filters out wide white popups/lines)
                    var outerWhite = 0
                    val ringOffsets = arrayOf(-14 to 0, 14 to 0, 0 to -14, 0 to 14)
                    for ((ox, oy) in ringOffsets) {
                        val sx = (x + ox).coerceIn(0, stripBmp.width - 1)
                        val sy = (y + oy).coerceIn(0, stripBmp.height - 1)
                        val op = stripBmp.getPixel(sx, sy)
                        if (Color.red(op) > 215 && Color.green(op) > 215 && Color.blue(op) > 215) {
                            outerWhite++
                        }
                    }
                    if (outerWhite <= 1 && coreWhite > bestCompactness) {
                        bestCompactness = coreWhite
                        bestX = x.toFloat()
                        bestY = screenY.toFloat()
                    }
                }
            }
        }
        return if (bestX > 0f) bestX to bestY else null
    }

    private fun findPlayerPaddleX(stripBmp: Bitmap, stripTopY: Int): Float {
        val y0 = ((screenH * 0.56f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
        val y1 = ((screenH * 0.65f).toInt() - stripTopY).coerceIn(y0 + 1, stripBmp.height)
        var sumX = 0L
        var hits = 0
        for (y in y0 until y1 step 4) {
            for (x in (screenW * 0.08f).toInt()..(screenW * 0.92f).toInt() step 4) {
                val p = stripBmp.getPixel(x, y)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                // Red player paddle
                if (r > 185 && g < 105 && b < 85) {
                    sumX += x
                    hits++
                }
            }
        }
        return if (hits >= 8) sumX.toFloat() / hits else -1f
    }

    private fun findRivalPaddleX(stripBmp: Bitmap, stripTopY: Int): Float {
        val y0 = ((screenH * 0.22f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
        val y1 = ((screenH * 0.30f).toInt() - stripTopY).coerceIn(y0 + 1, stripBmp.height)
        var sumX = 0L
        var hits = 0
        for (y in y0 until y1 step 4) {
            for (x in (screenW * 0.22f).toInt()..(screenW * 0.78f).toInt() step 4) {
                val p = stripBmp.getPixel(x, y)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                // Any non-navy paddle silhouette above far table edge
                if (r > 125 || g > 120 || b > 125) {
                    sumX += x
                    hits++
                }
            }
        }
        return if (hits >= 6) sumX.toFloat() / hits else screenW * 0.50f
    }

    /**
     * Perspective table half-width at screen Y (narrows toward rival, widens at player baseline).
     */
    private fun tableBoundsAtY(y: Float): Pair<Float, Float> {
        val topY = screenH * 0.34f
        val botY = screenH * 0.63f
        val t = ((y - topY) / (botY - topY)).coerceIn(0f, 1.15f)
        val halfW = screenW * (0.24f + 0.16f * t)
        return (screenW * 0.50f - halfW) to (screenW * 0.50f + halfW)
    }

    private fun grabLatestFrame() {
        val reader = imageReader ?: return
        if (!TableAccessibilityService.isScanningActive || isProcessing) return

        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        isProcessing = true
        val now = System.currentTimeMillis()

        try {
            val stripTopY = (screenH * 0.21f).toInt()
            val stripH = (screenH * 0.66f).toInt()
            val stripBmp = copyStripBitmap(image, screenW, stripTopY, stripH)
            image.close()

            fpsCounter++
            if (now - fpsWindowStart >= 1000L) {
                measuredFps = fpsCounter.coerceIn(1, 60)
                fpsCounter = 0
                fpsWindowStart = now
            }

            val service = TableAccessibilityService.instance
            if (service == null || stripBmp == null) {
                stripBmp?.recycle()
                return
            }

            val ball = findBall(stripBmp, stripTopY)
            if (ball == null) {
                // Check for white 'Play again' button around (80% W, 83.5% H)
                val py = ((screenH * 0.835f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
                val px = (screenW * 0.80f).toInt()
                val p = stripBmp.getPixel(px, py)
                if (Color.red(p) > 220 && Color.green(p) > 220 && Color.blue(p) > 220) {
                    service.tapPlayAgain(screenW * 0.80f, screenH * 0.835f)
                }
                prevBallX = -1f
                prevBallY = -1f
                smoothVx = 0f
                smoothVy = 0f
                stripBmp.recycle()
                service.clearPrediction()
                return
            }

            val (bx, by) = ball
            val playerX = findPlayerPaddleX(stripBmp, stripTopY)
            val rivalX = findRivalPaddleX(stripBmp, stripTopY)
            stripBmp.recycle()

            if (prevBallX >= 0f && prevBallY >= 0f && now > prevBallTime) {
                val dt = (now - prevBallTime) / 1000f
                if (dt in 0.008f..0.20f) {
                    val instVx = (bx - prevBallX) / dt
                    val instVy = (by - prevBallY) / dt

                    // Reset velocity smoothing immediately when ball is struck or bounces
                    smoothVx = if (smoothVx != 0f && instVx * smoothVx < 0f && abs(instVx) > 60f) {
                        instVx
                    } else {
                        smoothVx * 0.45f + instVx * 0.55f
                    }
                    smoothVy = if (smoothVy != 0f && instVy * smoothVy < 0f && abs(instVy) > 60f) {
                        instVy
                    } else {
                        smoothVy * 0.45f + instVy * 0.55f
                    }
                }
            }
            prevBallX = bx
            prevBallY = by
            prevBallTime = now

            val baselineY = screenH * 0.608f
            val (minBaseX, maxBaseX) = tableBoundsAtY(baselineY)

            var bounceX = -1f
            var bounceY = -1f
            var predX = bx

            if (smoothVy > 45f && by < baselineY) {
                // Ball is coming toward the player: project landing X at baselineY with side-edge bounce
                val timeToReach = ((baselineY - by) / smoothVy).coerceIn(0f, 1.4f)
                var rawLandX = bx + smoothVx * timeToReach
                val (edgeL, edgeR) = tableBoundsAtY((by + baselineY) * 0.5f)
                if (rawLandX < edgeL) {
                    val tBounce = ((edgeL - bx) / smoothVx).coerceIn(0f, timeToReach)
                    bounceX = edgeL
                    bounceY = by + smoothVy * tBounce
                    rawLandX = edgeL + (edgeL - rawLandX) * 0.85f
                } else if (rawLandX > edgeR) {
                    val tBounce = ((edgeR - bx) / smoothVx).coerceIn(0f, timeToReach)
                    bounceX = edgeR
                    bounceY = by + smoothVy * tBounce
                    rawLandX = edgeR - (rawLandX - edgeR) * 0.85f
                }
                predX = rawLandX.coerceIn(minBaseX, maxBaseX)
            } else {
                // Ball moving away: stage paddle centrally with slight bias opposite rival
                val centerBias = screenW * 0.50f + (screenW * 0.50f - rivalX) * 0.25f
                predX = (bx * 0.55f + centerBias * 0.45f).coerceIn(minBaseX, maxBaseX)
            }

            // Corner-shot slice target: aim away from rival paddle to find open table corner
            val openCornerDir = if (rivalX >= screenW * 0.50f) -1f else 1f
            val cornerOffset = openCornerDir * (screenW * 0.055f)
            val cornerTargetX = (predX + cornerOffset).coerceIn(minBaseX, maxBaseX)

            val sideTag = if (openCornerDir < 0f) "LEFT CORNER" else "RIGHT CORNER"
            val status = "⠿ ${measuredFps}fps | AIM: $sideTag"

            service.updatePrediction(
                status = status,
                ballX = bx,
                ballY = by,
                bounceX = bounceX,
                bounceY = bounceY,
                targetX = predX,
                targetY = baselineY,
                cornerTargetX = cornerTargetX,
                playerPaddleX = playerX,
                dragY = screenH * 0.74f
            )
        } catch (_: Exception) {
            try { image.close() } catch (_: Exception) {}
        } finally {
            isProcessing = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        TableAccessibilityService.isScanningActive = false
        workerHandler.removeCallbacks(pollRunnable)
        virtualDisplay?.release()
        mediaProjection?.stop()
        workerThread.quitSafely()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
