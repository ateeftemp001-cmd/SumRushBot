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
import kotlin.math.abs

class ArcheryAccessibilityService : AccessibilityService() {

    companion object {
        var instance: ArcheryAccessibilityService? = null
        var isScanningActive = false
    }

    private lateinit var windowManager: WindowManager
    private lateinit var infoPill: TextView
    private lateinit var pillParams: WindowManager.LayoutParams

    private lateinit var aimView: AimRingView
    private lateinit var aimParams: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastPillText = ""
    private var lastAimX = -1
    private var lastAimY = -1

    private class AimRingView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#442563EB")
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f) - 5f
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawCircle(cx, cy, 7f, dotPaint)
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
            text = "⠿ ARCHERY AIM: READY"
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

        val ringSize = 84
        aimView = AimRingView(this).apply { visibility = View.GONE }
        aimParams = WindowManager.LayoutParams(
            ringSize,
            ringSize,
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

    fun updateAimTarget(status: String, centerX: Float, centerY: Float) {
        val half = aimParams.width / 2
        val nx = (centerX - half).toInt()
        val ny = (centerY - half).toInt()

        mainHandler.post {
            if (::infoPill.isInitialized && status != lastPillText) {
                lastPillText = status
                infoPill.text = status
            }
            if (::aimView.isInitialized) {
                val wasHidden = aimView.visibility != View.VISIBLE
                if (wasHidden || abs(nx - lastAimX) > 2 || abs(ny - lastAimY) > 2) {
                    lastAimX = nx
                    lastAimY = ny
                    aimParams.x = nx
                    aimParams.y = ny
                    aimView.visibility = View.VISIBLE
                    try { windowManager.updateViewLayout(aimView, aimParams) } catch (_: Exception) {}
                }
            }
        }
    }

    fun hideAimTarget() {
        val idle = "⠿ ARCHERY AIM: SCAN..."
        mainHandler.post {
            if (::infoPill.isInitialized && lastPillText != idle) {
                lastPillText = idle
                infoPill.text = idle
            }
            if (::aimView.isInitialized && aimView.visibility != View.GONE) {
                aimView.visibility = View.GONE
                lastAimX = -1
                lastAimY = -1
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
