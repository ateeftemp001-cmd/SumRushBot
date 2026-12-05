package com.ateef.archerybot

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import android.widget.TextView

class ArcheryAccessibilityService : AccessibilityService() {

    companion object {
        var instance: ArcheryAccessibilityService? = null
        var isScanningActive = false
    }

    private lateinit var windowManager: WindowManager
    private lateinit var infoPill: TextView
    private lateinit var pillParams: WindowManager.LayoutParams

    private lateinit var aimView: GuideTargetView
    private lateinit var aimParams: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastPillText = ""
    private var lastAimX = Int.MIN_VALUE
    private var lastAimY = Int.MIN_VALUE
    private var lastDiameter = -1

    /**
     * Guide Target drawn to match the exact outer size & concentric rings of the Real Target.
     * Aim at the middle dot/crosshair of this Guide Target to hit the Real Target dead-center.
     */
    private class GuideTargetView(context: Context) : View(context) {
        private val outerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#262563EB")
            style = Paint.Style.FILL
        }
        private val outerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
        }
        private val midRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#8838BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val innerBullRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EE38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
        }
        private val centerCross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val centerDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val rOuter = (minOf(width, height) / 2f) - 4f
            if (rOuter <= 4f) return

            // Exact replica rings of the real archery target
            canvas.drawCircle(cx, cy, rOuter, outerFill)
            canvas.drawCircle(cx, cy, rOuter, outerRing)
            canvas.drawCircle(cx, cy, rOuter * 0.62f, midRing)
            canvas.drawCircle(cx, cy, rOuter * 0.25f, innerBullRing)

            // Crisp middle crosshair + center dot for exact alignment
            val crossLen = (rOuter * 0.16f).coerceIn(8f, 18f)
            canvas.drawLine(cx - crossLen, cy, cx + crossLen, cy, centerCross)
            canvas.drawLine(cx, cy - crossLen, cx, cy + crossLen, centerCross)
            canvas.drawCircle(cx, cy, 4.5f, centerDot)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        setupOverlays()
    }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        pillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 28
            y = 135
        }

        infoPill = TextView(this).apply {
            text = "⠿ 60FPS GUIDE: READY"
            setTextColor(Color.WHITE)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(22, 10, 24, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E61E3A8A"))
                cornerRadius = 40f
                setStroke(3, Color.parseColor("#38BDF8"))
            }
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        infoPill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = pillParams.x
                    initY = pillParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    pillParams.x = initX + (event.rawX - touchX).toInt()
                    pillParams.y = initY + (event.rawY - touchY).toInt()
                    try { windowManager.updateViewLayout(infoPill, pillParams) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }
        windowManager.addView(infoPill, pillParams)

        val defaultSize = 150
        aimView = GuideTargetView(this).apply { visibility = View.GONE }
        aimParams = WindowManager.LayoutParams(
            defaultSize,
            defaultSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        windowManager.addView(aimView, aimParams)
    }

    fun updateAimTarget(
        status: String,
        centerX: Float,
        centerY: Float,
        guideOuterRadiusPx: Float
    ) {
        val diameter = (guideOuterRadiusPx * 2f).toInt().coerceIn(76, 360)
        val half = diameter / 2
        val nx = (centerX - half).toInt()
        val ny = (centerY - half).toInt()

        mainHandler.post {
            if (::infoPill.isInitialized && status != lastPillText) {
                lastPillText = status
                infoPill.text = status
            }
            if (::aimView.isInitialized) {
                val wasHidden = aimView.visibility != View.VISIBLE
                if (wasHidden || nx != lastAimX || ny != lastAimY || diameter != lastDiameter) {
                    lastAimX = nx
                    lastAimY = ny
                    lastDiameter = diameter

                    aimParams.width = diameter
                    aimParams.height = diameter
                    aimParams.x = nx
                    aimParams.y = ny
                    aimView.visibility = View.VISIBLE
                    try {
                        windowManager.updateViewLayout(aimView, aimParams)
                        aimView.invalidate()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    fun hideAimTarget() {
        val idle = "⠿ 60FPS GUIDE: SCAN..."
        mainHandler.post {
            if (::infoPill.isInitialized && lastPillText != idle) {
                lastPillText = idle
                infoPill.text = idle
            }
            if (::aimView.isInitialized && aimView.visibility != View.GONE) {
                aimView.visibility = View.GONE
                lastAimX = Int.MIN_VALUE
                lastAimY = Int.MIN_VALUE
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        try {
            if (::infoPill.isInitialized) windowManager.removeView(infoPill)
            if (::aimView.isInitialized) windowManager.removeView(aimView)
        } catch (_: Exception) {}
    }
}
