package `in`.quantrinity.quanty

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Quanty Guide Mode ink overlay.
 *
 * Clean-room Kotlin implementation of a translucent, click-through guidance layer that draws
 * glowing arrows, rings and step callouts over ANY Android app while the user keeps tapping
 * freely underneath. It can only be created from an AccessibilityService context and uses
 * [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY].
 *
 * The full-screen ink canvas is created with FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE |
 * FLAG_LAYOUT_IN_SCREEN so it never intercepts touches. A separate compact HUD pill
 * ("Quanty Listening · Tap to Ripcord") is the only touchable window and calls [ripcord] to
 * clear the ink immediately.
 */
class QuantyInkOverlay(private val service: AccessibilityService) {

    private val windowManager =
        service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = service.resources.displayMetrics.density

    private var inkView: InkView? = null
    private var hudView: TextView? = null
    private var inkParams: WindowManager.LayoutParams? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var attached = false

    /** Invoked when the user taps the ripcord pill; the owning service clears + decelerates. */
    var onRipcord: (() -> Unit)? = null

    private data class InkStep(
        val type: String,
        val x: Float,
        val y: Float,
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val text: String,
    )

    fun draw(stepsJson: JSONArray): Boolean {
        val width = service.resources.displayMetrics.widthPixels.toFloat()
        val height = service.resources.displayMetrics.heightPixels.toFloat()
        if (width <= 0f || height <= 0f) return false
        val steps = ArrayList<InkStep>()
        for (i in 0 until stepsJson.length()) {
            val obj = stepsJson.optJSONObject(i) ?: continue
            val step = parseStep(obj, width, height) ?: continue
            steps.add(step)
        }
        if (steps.isEmpty()) return false
        return runOnMain {
            try {
                ensureInkWindow()
                ensureHudWindow()
                inkView?.setSteps(steps)
                true
            } catch (ignored: Exception) {
                false
            }
        } ?: false
    }

    fun clear() {
        runOnMain {
            try {
                inkView?.stopAnimation()
                inkView?.let { windowManager.removeViewImmediate(it) }
            } catch (ignored: Exception) {
            }
            try {
                hudView?.let { windowManager.removeViewImmediate(it) }
            } catch (ignored: Exception) {
            }
            inkView = null
            hudView = null
            attached = false
        }
    }

    fun destroy() {
        clear()
        onRipcord = null
    }

    private fun ripcord() {
        clear()
        try {
            onRipcord?.invoke()
        } catch (ignored: Exception) {
        }
    }

    private fun ensureInkWindow() {
        if (inkView != null && attached) return
        val view = InkView(service).also { inkView = it }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "QuantyGuideInk"
        }
        inkParams = params
        windowManager.addView(view, params)
        attached = true
    }

    private fun ensureHudWindow() {
        if (hudView != null) return
        val pill = TextView(service).apply {
            text = "Quanty Listening · Tap to Ripcord"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            val padH = dp(14f).toInt()
            val padV = dp(8f).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999f)
                setColor(Color.parseColor("#E60C0E20"))
                setStroke(dp(1f).toInt(), Color.parseColor("#CC7B61FF"))
            }
            elevation = dp(6f)
            isClickable = true
            isFocusable = false
            contentDescription = "Quanty Listening. Tap to ripcord and stop guide mode."
            setOnClickListener { ripcord() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusBarHeight() + dp(8f).toInt()
            title = "QuantyListeningPill"
        }
        hudParams = params
        hudView = pill
        windowManager.addView(pill, params)
    }

    private fun statusBarHeight(): Int {
        val id = service.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) service.resources.getDimensionPixelSize(id) else dp(24f).toInt()
    }

    private fun dp(value: Float): Float = value * density

    private fun parseStep(obj: JSONObject, screenW: Float, screenH: Float): InkStep? {
        val type = obj.optString("type", "").trim().lowercase()
        val x = clamp(obj.optDouble("x", Double.NaN), screenW)
        val y = clamp(obj.optDouble("y", Double.NaN), screenH)
        val x1 = clamp(obj.optDouble("x1", Double.NaN), screenW)
        val y1 = clamp(obj.optDouble("y1", Double.NaN), screenH)
        val x2 = clamp(obj.optDouble("x2", Double.NaN), screenW)
        val y2 = clamp(obj.optDouble("y2", Double.NaN), screenH)
        val text = (obj.optString("text", "") + obj.optString("label", "")).trim().take(120)
        return when (type) {
            "arrow" -> {
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) return null
                InkStep(type, 0f, 0f, x1, y1, x2, y2, text)
            }
            "ring" -> {
                if (x.isNaN() || y.isNaN()) return null
                InkStep(type, x, y, 0f, 0f, 0f, 0f, text)
            }
            "callout" -> {
                if (x.isNaN() || y.isNaN() || text.isEmpty()) return null
                InkStep(type, x, y, x1, y1, x2, y2, text)
            }
            else -> null
        }
    }

    private fun clamp(value: Double, max: Float): Float {
        if (value.isNaN() || value.isInfinite()) return Float.NaN
        return value.toFloat().coerceIn(0f, max)
    }

    private fun <T> runOnMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                block()
            } catch (ignored: Exception) {
                null
            }
        }
        var result: T? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                result = block()
            } catch (ignored: Exception) {
            } finally {
                latch.countDown()
            }
        }
        return try {
            latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
            result
        } catch (ignored: Exception) {
            null
        }
    }

    private inner class InkView(context: Context) : View(context) {
        private var steps: List<InkStep> = emptyList()
        private var phase = 0f
        private val flicker = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(90, 123, 97, 255)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#B9A8FF")
        }
        private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#22D3EE")
        }
        private val ringFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(45, 34, 211, 238)
        }
        private val calloutFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#E60C0E20")
        }
        private val calloutBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.parseColor("#CC7B61FF")
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        fun setSteps(newSteps: List<InkStep>) {
            steps = newSteps
            invalidate()
        }

        fun stopAnimation() {
            try {
                flicker.cancel()
            } catch (ignored: Exception) {
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!flicker.isStarted) flicker.start()
        }

        override fun onDetachedFromWindow() {
            stopAnimation()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pulse = 0.5f + 0.5f * sin(phase * Math.PI * 2.0).toFloat()
            for (step in steps) {
                when (step.type) {
                    "arrow" -> drawArrow(canvas, step, pulse)
                    "ring" -> drawRing(canvas, step, pulse)
                    "callout" -> drawCallout(canvas, step, pulse)
                }
            }
        }

        private fun drawArrow(canvas: Canvas, step: InkStep, pulse: Float) {
            glowPaint.strokeWidth = dp(14f) + pulse * dp(3f)
            strokePaint.strokeWidth = dp(4f)
            canvas.drawLine(step.x1, step.y1, step.x2, step.y2, glowPaint)
            canvas.drawLine(step.x1, step.y1, step.x2, step.y2, strokePaint)
            val angle = atan2((step.y2 - step.y1).toDouble(), (step.x2 - step.x1).toDouble())
            val head = dp(16f)
            val left = angle + Math.PI * 0.82
            val right = angle - Math.PI * 0.82
            canvas.drawLine(
                step.x2,
                step.y2,
                step.x2 + (cos(left) * head).toFloat(),
                step.y2 + (sin(left) * head).toFloat(),
                accentPaint.apply { strokeWidth = dp(4f) },
            )
            canvas.drawLine(
                step.x2,
                step.y2,
                step.x2 + (cos(right) * head).toFloat(),
                step.y2 + (sin(right) * head).toFloat(),
                accentPaint.apply { strokeWidth = dp(4f) },
            )
        }

        private fun drawRing(canvas: Canvas, step: InkStep, pulse: Float) {
            val base = dp(26f) + pulse * dp(6f)
            ringFillPaint.alpha = 35 + (pulse * 30).toInt()
            canvas.drawCircle(step.x, step.y, base, ringFillPaint)
            glowPaint.strokeWidth = dp(10f)
            canvas.drawCircle(step.x, step.y, base, glowPaint)
            accentPaint.strokeWidth = dp(3.5f)
            canvas.drawCircle(step.x, step.y, base, accentPaint)
            accentPaint.strokeWidth = dp(2f)
            canvas.drawCircle(step.x, step.y, base + dp(8f) + pulse * dp(4f), accentPaint.apply {
                alpha = 120
            })
            accentPaint.alpha = 255
        }

        private fun drawCallout(canvas: Canvas, step: InkStep, pulse: Float) {
            val screenW = width.toFloat().takeIf { it > 0f }
                ?: service.resources.displayMetrics.widthPixels.toFloat()
            val screenH = height.toFloat().takeIf { it > 0f }
                ?: service.resources.displayMetrics.heightPixels.toFloat()
            val padH = dp(12f)
            val padV = dp(8f)
            val maxTextWidth = (screenW - dp(48f)).coerceAtLeast(dp(120f))
            var label = step.text.take(80)
            while (label.length > 4 && textPaint.measureText(label) > maxTextWidth) {
                label = label.dropLast(2) + "…"
            }
            val textWidth = textPaint.measureText(label)
            val boxW = (textWidth + padH * 2).coerceAtMost(screenW - dp(16f))
            val boxH = dp(36f)
            val desiredLeft = step.x + dp(14f)
            val left = desiredLeft.coerceIn(dp(8f), (screenW - boxW - dp(8f)).coerceAtLeast(dp(8f)))
            val top = (step.y - boxH - dp(10f)).coerceIn(dp(8f), (screenH - boxH - dp(8f)).coerceAtLeast(dp(8f)))
            val rect = RectF(left, top, left + boxW, top + boxH)
            // Anchor dot + short leader from callout to the target point.
            val anchorPaint = accentPaint.apply {
                strokeWidth = dp(2f)
                alpha = 190 + (pulse * 60).toInt()
            }
            canvas.drawLine(step.x, step.y, rect.centerX(), rect.bottom, anchorPaint)
            canvas.drawCircle(step.x, step.y, dp(5f), ringFillPaint)
            canvas.drawCircle(step.x, step.y, dp(5f), accentPaint.apply { strokeWidth = dp(2f); alpha = 255 })
            canvas.drawRoundRect(rect, dp(12f), dp(12f), calloutFillPaint)
            canvas.drawRoundRect(rect, dp(12f), dp(12f), calloutBorderPaint)
            val textBaseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, rect.left + padH, textBaseline, textPaint)
        }
    }
}
