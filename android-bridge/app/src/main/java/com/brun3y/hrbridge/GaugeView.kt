package com.brun3y.hrbridge

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Gauge circular de %FCmáx, como el del dashboard web: arco completo que
 * arranca arriba, teñido con el color de zona y con glow, porcentaje en el
 * centro. Solo existe en el layout horizontal; en vertical no se infla.
 */
class GaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    /** %FCmáx objetivo (null = sin señal) y valor mostrado (animado). */
    private var targetPct: Double? = null
    private var shownPct: Double = 0.0
    private var arcColor: Int = ContextCompat.getColor(context, R.color.accent)
    private var animator: ValueAnimator? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f * density
        color = withAlpha(
            ContextCompat.getColor(context, R.color.panel_edge), 217
        )
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 16f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textSize = 25f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_muted)
        textSize = 9f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun setData(pctMax: Double?, color: Int) {
        arcColor = color
        if (pctMax == targetPct) {
            invalidate()
            return
        }
        targetPct = pctMax
        animator?.cancel()
        val from = shownPct
        val to = pctMax ?: 0.0
        if (kotlin.math.abs(to - from) < 0.5) {
            shownPct = to
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(from.toFloat(), to.toFloat()).apply {
            duration = 450L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                shownPct = (it.animatedValue as Float).toDouble()
                invalidate()
            }
            start()
        }
    }

    /** Solo tiñe el arco (transición de color de zona en curso). */
    fun setColor(color: Int) {
        arcColor = color
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        // Margen para que el glow no se recorte en los bordes.
        val inset = 10f * density
        val rect = RectF(
            cx - size / 2f + inset, cy - size / 2f + inset,
            cx + size / 2f - inset, cy + size / 2f - inset
        )

        canvas.drawArc(rect, 0f, 360f, false, trackPaint)

        val frac = (shownPct / 100.0).coerceIn(0.0, 1.0).toFloat()
        if (frac > 0f) {
            glowPaint.color = withAlpha(arcColor, 70)
            canvas.drawArc(rect, -90f, 360f * frac, false, glowPaint)
            arcPaint.color = arcColor
            canvas.drawArc(rect, -90f, 360f * frac, false, arcPaint)
        }

        val pctText = if (targetPct == null) "—" else "${shownPct.roundToInt()}%"
        canvas.drawText(pctText, cx, cy + pctPaint.textSize * 0.35f, pctPaint)
        canvas.drawText(
            context.getString(R.string.gauge_label),
            cx, cy + pctPaint.textSize * 0.35f + 15f * density, labelPaint
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
