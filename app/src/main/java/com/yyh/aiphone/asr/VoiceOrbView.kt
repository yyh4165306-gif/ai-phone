package com.yyh.aiphone.asr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Bixby-like animated voice orb: a soft blue/violet glow, expanding rings and three orbiting
 * sparks. The ambient animation only runs while [setActive] is true, so the capture screen is
 * completely idle once it closes.
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    @Volatile
    private var active = true

    @Volatile
    private var level = 0f

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (value) postInvalidateOnAnimation() else invalidate()
    }

    fun setLevel(value: Float) {
        level = value.coerceIn(0f, 1f)
        if (active) postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val base = min(width, height) / 2f
        val phase = if (active) {
            (SystemClock.uptimeMillis() % ANIMATION_PERIOD_MS) / ANIMATION_PERIOD_MS.toFloat()
        } else {
            0.25f
        }
        val pulse = if (active) (0.5f + 0.5f * sin(phase * TWO_PI)).toFloat() else 0.35f
        val energy = 0.18f + level * 0.55f

        glowPaint.shader = RadialGradient(
            cx,
            cy,
            base * (0.95f + 0.12f * pulse + 0.10f * level),
            intArrayOf(
                withAlpha(GLOW_CENTER, (120 + 70 * pulse + 40 * level).toInt()),
                withAlpha(GLOW_EDGE, (55 + 35 * pulse).toInt()),
                0x00000000,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, base * 0.96f, glowPaint)

        // Three concentric rings expand outward and fade, giving the impression of listening.
        for (index in 0 until 3) {
            val ringPhase = (phase + index / 3f) % 1f
            val radius = base * (0.42f + 0.42f * ringPhase + 0.06f * level)
            ringPaint.color = withAlpha(
                if (index % 2 == 0) RING_BLUE else RING_VIOLET,
                ((1f - ringPhase) * (60 + 90 * energy)).toInt().coerceIn(0, 255),
            )
            canvas.drawCircle(cx, cy, radius, ringPaint)
        }

        // Orbiting sparks.
        sparkPaint.color = withAlpha(SPARK, (120 + 100 * energy).toInt())
        for (index in 0 until 3) {
            val angle = phase * TWO_PI + index * TWO_PI / 3f
            val orbit = base * (0.58f + 0.08f * index + 0.04f * pulse)
            val x = cx + cos(angle) * orbit
            val y = cy + sin(angle) * orbit
            canvas.drawCircle(x, y, dp(2.2f + index * 0.7f), sparkPaint)
        }

        val coreRadius = base * (0.28f + energy * 0.13f + pulse * 0.03f)
        corePaint.shader = LinearGradient(
            cx - coreRadius,
            cy - coreRadius,
            cx + coreRadius,
            cy + coreRadius,
            intArrayOf(CORE_LIGHT, CORE_BLUE, CORE_VIOLET),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, coreRadius, corePaint)

        if (active) postInvalidateOnAnimation()
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val ANIMATION_PERIOD_MS = 2800L
        const val TWO_PI = (Math.PI * 2).toFloat()
        const val GLOW_CENTER = 0xFF5E7CFF.toInt()
        const val GLOW_EDGE = 0xFF3ED6FF.toInt()
        const val RING_BLUE = 0xFF6FA8FF.toInt()
        const val RING_VIOLET = 0xFFB98AFF.toInt()
        const val SPARK = 0xFFD9E6FF.toInt()
        const val CORE_LIGHT = 0xFFFFFFFF.toInt()
        const val CORE_BLUE = 0xFF7C9CFF.toInt()
        const val CORE_VIOLET = 0xFF6B4DDB.toInt()
    }
}
