package com.ateef.kingoftablebot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView

class TableAccessibilityService : AccessibilityService() {

    companion object {
        var instance: TableAccessibilityService? = null
        var isScanningActive = false
        @Volatile var isAutoPlayMode = false
    }

    private lateinit var windowManager: WindowManager
    private lateinit var controlBar: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var modeBtn: TextView
    private lateinit var barParams: WindowManager.LayoutParams

    private lateinit var tableOverlay: TableGuideOverlayView
    private lateinit var overlayParams: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastStatus = ""
    private var lastGestureTime = 0L

    private class TableGuideOverlayView(context: Context) : View(context) {
        var active = false
        var ballX = -1f
        var ballY = -1f
        var bounceX = -1f
        var bounceY = -1f
        var targetX = -1f
        var targetY = -1f
        var cornerTargetX = -1f

        private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DD38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6.5f
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(18f, 12f), 0f)
        }
        private val sliceArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EE4ADE80")
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
        }
        private val ballRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val paddleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#552563EB")
            style = Paint.Style.FILL
        }
        private val paddleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!active || targetX <= 0f || targetY <= 0f) return

            // 1. Highlight tracked ping-pong ball + predicted trajectory path
            if (ballX > 0f && ballY > 0f) {
                canvas.drawCircle(ballX, ballY, 22f, ballRingPaint)
                val path = Path().apply {
                    moveTo(ballX, ballY)
                    if (bounceX > 0f && bounceY > 0f) {
                        lineTo(bounceX, bounceY)
                    }
                    lineTo(targetX, targetY)
                }
                canvas.drawPath(path, rayPaint)
            }

            // 2. Draw Blue Guide Paddle Circle at predicted baseline intercept
            val r = width * 0.068f
            canvas.drawCircle(targetX, targetY, r, paddleFillPaint)
            canvas.drawCircle(targetX, targetY, r, paddleRingPaint)
            canvas.drawCircle(targetX, targetY, 7f, centerDotPaint)

            // 3. Draw green corner-slice indicator arrow showing open-corner return angle
            if (cornerTargetX > 0f && kotlin.math.abs(cornerTargetX - targetX) > 12f) {
                canvas.drawLine(targetX, targetY, cornerTargetX, targetY - 26f, sliceArrowPaint)
                canvas.drawCircle(cornerTargetX, targetY - 26f, 6f, sliceArrowPaint)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        setupOverlays()
    }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        tableOverlay = TableGuideOverlayView(this)
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        windowManager.addView(tableOverlay, overlayParams)

        barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 128
        }

        controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(18, 8, 14, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB18181B"))
                cornerRadius = 40f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        statusText = TextView(this).apply {
            text = "⠿ 60fps | READY"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 14, 0)
        }

        modeBtn = TextView(this).apply {
            text = "✋ GUIDE"
            setTextColor(Color.BLACK)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(18, 7, 18, 7)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FBBF24"))
                cornerRadius = 28f
            }
            setOnClickListener {
                isAutoPlayMode = !isAutoPlayMode
                if (isAutoPlayMode) {
                    text = "⚡ AUTO"
                    (background as GradientDrawable).setColor(Color.parseColor("#4ADE80"))
                } else {
                    text = "✋ GUIDE"
                    (background as GradientDrawable).setColor(Color.parseColor("#FBBF24"))
                }
            }
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        controlBar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = barParams.x
                    initY = barParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = initX + (event.rawX - touchX).toInt()
                    barParams.y = initY + (event.rawY - touchY).toInt()
                    try { windowManager.updateViewLayout(controlBar, barParams) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        controlBar.addView(statusText)
        controlBar.addView(modeBtn)
        windowManager.addView(controlBar, barParams)
    }

    fun updatePrediction(
        status: String,
        ballX: Float,
        ballY: Float,
        bounceX: Float,
        bounceY: Float,
        targetX: Float,
        targetY: Float,
        cornerTargetX: Float,
        playerPaddleX: Float,
        dragY: Float
    ) {
        mainHandler.post {
            if (::statusText.isInitialized && status != lastStatus) {
                lastStatus = status
                statusText.text = status
            }
            if (::tableOverlay.isInitialized) {
                tableOverlay.active = true
                tableOverlay.ballX = ballX
                tableOverlay.ballY = ballY
                tableOverlay.bounceX = bounceX
                tableOverlay.bounceY = bounceY
                tableOverlay.targetX = targetX
                tableOverlay.targetY = targetY
                tableOverlay.cornerTargetX = cornerTargetX
                tableOverlay.invalidate()
            }
        }

        if (isAutoPlayMode) {
            val now = System.currentTimeMillis()
            if (now - lastGestureTime >= 75L) {
                lastGestureTime = now
                val startX = if (playerPaddleX > 0f) playerPaddleX else targetX
                val endX = if (ballY > targetY - 190f && cornerTargetX > 0f) cornerTargetX else targetX
                val path = Path().apply {
                    moveTo(startX, dragY)
                    lineTo(endX, dragY)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            }
        }
    }

    fun tapPlayAgain(x: Float, y: Float) {
        if (!isAutoPlayMode) return
        val now = System.currentTimeMillis()
        if (now - lastGestureTime >= 900L) {
            lastGestureTime = now
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 40L)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    fun clearPrediction() {
        val idle = "⠿ 60fps | SCAN..."
        mainHandler.post {
            if (::statusText.isInitialized && lastStatus != idle) {
                lastStatus = idle
                statusText.text = idle
            }
            if (::tableOverlay.isInitialized && tableOverlay.active) {
                tableOverlay.active = false
                tableOverlay.invalidate()
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        try {
            if (::controlBar.isInitialized) windowManager.removeView(controlBar)
            if (::tableOverlay.isInitialized) windowManager.removeView(tableOverlay)
        } catch (_: Exception) {}
    }
}
