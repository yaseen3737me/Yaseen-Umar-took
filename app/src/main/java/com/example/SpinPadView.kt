package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.example.model.SpinParameters
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Interactive 2D Cue Ball Spin Pad for 8 Ball Pool.
 * Allows dragging the impact tip anywhere across the ball to set English (sidespin)
 * and Draw/Follow (top/backspin).
 */
class SpinPadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var currentSpin: SpinParameters = SpinParameters()
        private set

    var onSpinChanged: ((SpinParameters) -> Unit)? = null

    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ballOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCBD5E1.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x5594A3B8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }

    private val centerPipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF64748B.toInt()
        style = Paint.Style.FILL
    }

    // Draggable Impact Tip (Chalk Marker)
    private val tipGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FF1744.toInt()
        style = Paint.Style.FILL
    }

    private val tipCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF1744.toInt() // Vibrant red chalk tip
        style = Paint.Style.FILL
    }

    private val tipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    fun setSpin(spin: SpinParameters) {
        currentSpin = spin
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val cx = width / 2f
                val cy = height / 2f
                val radius = (minOf(cx, cy) - 12f).coerceAtLeast(10f)

                val dx = event.x - cx
                val dy = event.y - cy
                val dist = sqrt(dx * dx + dy * dy)

                val clampedDist = dist.coerceAtMost(radius * 0.88f)
                val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())

                val tipX = if (dist > 0.001f) (clampedDist * cos(angle)).toFloat() else 0f
                val tipY = if (dist > 0.001f) (clampedDist * sin(angle)).toFloat() else 0f

                // Convert to -1..1 coordinates (X is sideSpin: right +, Y is topSpin: up +)
                val normX = (tipX / (radius * 0.88f)).coerceIn(-1f, 1f)
                val normY = (-tipY / (radius * 0.88f)).coerceIn(-1f, 1f)

                currentSpin = SpinParameters(topSpin = normY, sideSpin = normX)
                onSpinChanged?.invoke(currentSpin)
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = (minOf(cx, cy) - 12f).coerceAtLeast(10f)

        // 3D Ball Shading Gradient
        ballPaint.shader = RadialGradient(
            cx - radius * 0.3f,
            cy - radius * 0.3f,
            radius * 1.3f,
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFE2E8F0.toInt(), 0xFF94A3B8.toInt()),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )

        // Outer Cue Ball & Shadow Outline
        canvas.drawCircle(cx, cy, radius, ballPaint)
        canvas.drawCircle(cx, cy, radius, ballOutlinePaint)

        // Spin Alignment Crosshairs & Guides
        canvas.drawLine(cx - radius * 0.75f, cy, cx + radius * 0.75f, cy, gridPaint)
        canvas.drawLine(cx, cy - radius * 0.75f, cx, cy + radius * 0.75f, gridPaint)
        canvas.drawCircle(cx, cy, radius * 0.5f, gridPaint)
        canvas.drawCircle(cx, cy, 3f, centerPipPaint)

        // Position of Draggable Red Chalk Tip
        val maxOffset = radius * 0.88f
        val tipX = cx + currentSpin.sideSpin * maxOffset
        val tipY = cy - currentSpin.topSpin * maxOffset // topSpin > 0 is up

        // Render Impact Tip
        canvas.drawCircle(tipX, tipY, 14f, tipGlowPaint)
        canvas.drawCircle(tipX, tipY, 8.5f, tipCorePaint)
        canvas.drawCircle(tipX, tipY, 8.5f, tipBorderPaint)
    }
}
