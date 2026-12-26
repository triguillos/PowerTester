package com.powertester.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.ceil
import kotlin.math.max

/** Gráfica de los vatios de los últimos 2 minutos. */
class PowerChart(context: Context) : View(context) {
    private val values = ArrayDeque<Double>()
    private val capacity = 240 // 240 muestras x 0,5 s = 2 min
    private val dp = resources.displayMetrics.density

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38D39F"); strokeWidth = 2.5f * dp; style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2238D39F"); style = Paint.Style.FILL
    }
    private val grid = Paint().apply { color = Color.parseColor("#2A313C"); strokeWidth = 1f * dp }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A94A6"); textSize = 11f * dp
    }
    private val cut = Paint().apply { color = Color.parseColor("#FF3B30"); strokeWidth = 2f * dp }

    fun push(w: Double) {
        values.addLast(w)
        while (values.size > capacity) values.removeFirst()
        invalidate()
    }

    fun clear() { values.clear(); invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val top = 8 * dp; val bottom = h - 6 * dp; val left = 30 * dp
        val maxV = max(5.0, ceil((values.maxOrNull() ?: 0.0) / 5.0) * 5.0)
        for (i in 0..4) {
            val y = bottom - (bottom - top) * i / 4f
            c.drawLine(left, y, w, y, grid)
            c.drawText("${(maxV * i / 4).toInt()}", 0f, y + 4 * dp, label)
        }
        if (values.size < 2) return
        val step = (w - left) / (capacity - 1)
        val x0 = w - (values.size - 1) * step
        val p = Path(); val f = Path()
        values.forEachIndexed { i, v ->
            val x = x0 + i * step
            val y = (bottom - (bottom - top) * (max(0.0, v) / maxV)).toFloat()
            if (i == 0) { p.moveTo(x, y); f.moveTo(x, bottom); f.lineTo(x, y) } else { p.lineTo(x, y); f.lineTo(x, y) }
            if (v <= 0.0) c.drawLine(x, top, x, bottom, cut)
        }
        f.lineTo(w, bottom); f.close()
        c.drawPath(f, fill); c.drawPath(p, line)
        c.drawText("W", left + 4 * dp, top + 10 * dp, label)
    }
}
