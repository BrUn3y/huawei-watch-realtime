package com.brun3y.hrbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.max
import kotlin.math.min

/**
 * Gráfica en vivo del historial de FC, estilo dashboard web: línea neón con
 * glow sobre negro, área translúcida bajo la curva y punta actual brillante.
 * Muestra los últimos [WINDOW_MS] (10 min) de muestras que la actividad le
 * pasa con [setData]; se redibuja solo cuando llegan datos (~1 vez/s).
 */
class HrChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Muestras (epoch ms, bpm) en orden cronológico. */
    private var samples: List<Pair<Long, Int>> = emptyList()

    /** Color de zona vigente; tiñe línea, glow y punta. */
    private var lineColor: Int = ContextCompat.getColor(context, R.color.accent)

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.panel_edge)
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_muted)
        textSize = 14f * density
        textAlign = Paint.Align.CENTER
    }

    fun setData(newSamples: List<Pair<Long, Int>>, color: Int) {
        samples = newSamples
        lineColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Rejilla tenue, como el fondo del panel del dashboard.
        for (i in 1..3) {
            val y = h * i / 4f
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        if (samples.size < 2) {
            canvas.drawText(
                context.getString(R.string.chart_empty),
                w / 2f,
                h / 2f + emptyPaint.textSize / 3f,
                emptyPaint
            )
            return
        }

        val endTs = samples.last().first
        val startTs = endTs - WINDOW_MS
        val visible = samples.filter { it.first >= startTs }
        if (visible.size < 2) return

        // Escala Y dinámica con margen, amplitud mínima para que la curva
        // no se exagere en reposo.
        var lo = visible.minOf { it.second }.toFloat()
        var hi = visible.maxOf { it.second }.toFloat()
        val pad = max(8f, (hi - lo) * 0.15f)
        lo -= pad
        hi += pad
        if (hi - lo < 40f) {
            val mid = (hi + lo) / 2f
            lo = mid - 20f
            hi = mid + 20f
        }
        lo = max(0f, lo)

        val padX = 6f * density
        val padTop = 10f * density
        val padBottom = 8f * density
        fun x(ts: Long): Float =
            padX + (w - 2f * padX) * ((ts - startTs).toFloat() / WINDOW_MS.toFloat())
        fun y(bpm: Int): Float =
            padTop + (h - padTop - padBottom) * (1f - (bpm - lo) / (hi - lo))

        val line = Path()
        visible.forEachIndexed { i, (ts, bpm) ->
            if (i == 0) line.moveTo(x(ts), y(bpm)) else line.lineTo(x(ts), y(bpm))
        }

        // Área translúcida bajo la curva.
        val area = Path(line)
        area.lineTo(x(visible.last().first), h - padBottom)
        area.lineTo(x(visible.first().first), h - padBottom)
        area.close()
        areaPaint.color = withAlpha(lineColor, 36)
        canvas.drawPath(area, areaPaint)

        // Glow: trazo grueso translúcido bajo la línea principal.
        glowPaint.color = withAlpha(lineColor, 70)
        canvas.drawPath(line, glowPaint)
        linePaint.color = lineColor
        canvas.drawPath(line, linePaint)

        // Punta actual: halo de zona + núcleo blanco.
        val last = visible.last()
        val lx = min(w - padX, x(last.first))
        val ly = y(last.second)
        haloPaint.color = withAlpha(lineColor, 110)
        canvas.drawCircle(lx, ly, 10f * density, haloPaint)
        canvas.drawCircle(lx, ly, 4f * density, tipPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    companion object {
        /** Ventana visible: últimos 10 minutos, como el dashboard web. */
        const val WINDOW_MS = 10 * 60 * 1000L
    }
}
