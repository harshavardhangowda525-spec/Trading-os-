package com.tradeos.ai.ui.chart

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Lightweight Canvas Equity Curve & Drawdown Visualizer for the Performance Analytics Workspace (Section 16).
 */
class EquityCurveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var points: List<Pair<Long, Double>> = emptyList()
    private var initialCapital: Double = 100_000.0

    private val bgPaint = Paint().apply { color = Color.parseColor("#0D121B") }
    private val baseLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        strokeWidth = 2f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        strokeWidth = 3.2f
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6EDF7")
        textSize = 22f
        typeface = Typeface.MONOSPACE
    }

    fun setEquityCurve(curve: List<Pair<Long, Double>>, baselineCapital: Double) {
        this.points = curve
        this.initialCapital = baselineCapital
        val latest = curve.lastOrNull()?.second ?: baselineCapital
        linePaint.color = if (latest >= baselineCapital) Color.parseColor("#10B981") else Color.parseColor("#EF4444")
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        if (points.isEmpty() || w < 100f || h < 80f) {
            canvas.drawText("Simulated Equity Curve (No closed paper trades yet)", 24f, h / 2f, labelPaint)
            return
        }

        val minEq = minOf(initialCapital, points.minOf { it.second }) - 150.0
        val maxEq = maxOf(initialCapital, points.maxOf { it.second }) + 150.0
        val span = (maxEq - minEq).coerceAtLeast(1.0)
        val padL = 24f
        val padR = 24f
        val padT = 38f
        val padB = 24f

        fun toY(v: Double): Float = (padT + (h - padT - padB) * (1.0 - (v - minEq) / span)).toFloat()

        val baseY = toY(initialCapital)
        canvas.drawLine(padL, baseY, w - padR, baseY, baseLinePaint)

        if (points.size == 1) {
            canvas.drawCircle(w / 2f, toY(points.first().second), 6f, linePaint)
        } else {
            val path = Path()
            for ((idx, pt) in points.withIndex()) {
                val x = padL + ((w - padL - padR) * idx.toFloat() / (points.size - 1).toFloat())
                val y = toY(pt.second)
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, linePaint)
        }

        val latest = points.last().second
        canvas.drawText(
            String.format("Simulated Net Equity Curve | Start ₹%.0f -> Current ₹%.2f", initialCapital, latest),
            padL,
            26f,
            labelPaint
        )
    }
}
