package io.github.lakie.treadmill.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import io.github.lakie.treadmill.console.route.RouteProfile

/**
 * Профіль висот маршруту: заливка під лінією висоти, ділянки, де нахил обрізано лімітом профілю, —
 * кольором нахилу, пройдене — світліше, «ви тут» — вертикальна риска. Лише малює.
 */
class ElevationView(context: Context) : View(context) {
    private var xs = FloatArray(0) // частка дистанції 0..1
    private var ys = FloatArray(0) // частка висоти 0..1
    private var clipped = BooleanArray(0)
    private var position: Float? = null
    private val area = Path()
    private val line = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.SURFACE_3 }
    private val donePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Palette.SPEED and 0x00FFFFFF) or 0x55000000 }
    private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Palette.INCLINE and 0x00FFFFFF) or 0xAA000000.toInt() }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.TEXT_2
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.TEXT
        strokeWidth = context.dp(3).toFloat()
    }

    /** Новий маршрут (або ліміт профілю змінився). */
    fun setRoute(p: RouteProfile?, limitPercent: Int?) {
        if (p == null) {
            xs = FloatArray(0)
            invalidate()
            return
        }
        val series = p.elevationSeries(SAMPLES)
        val lo = series.minOf { it.second }
        val hi = series.maxOf { it.second }
        // Рівний маршрут не розтягуємо на всю висоту: щонайменше 20 м по вертикалі.
        val span = maxOf(hi - lo, MIN_SPAN_M)
        xs = FloatArray(series.size) { i -> (series[i].first / p.totalMeters).toFloat() }
        ys = FloatArray(series.size) { i -> ((series[i].second - lo) / span).toFloat() }
        clipped = BooleanArray(series.size) { i ->
            val m = series[i].first
            limitPercent != null && RouteProfile.clampIncline(p.gradeAt(m), null) > p.inclineFor(m, limitPercent)
        }
        invalidate()
    }

    /** Частка пройденого 0..1; null — маршрут не йде. */
    fun setPosition(fraction: Float?) {
        val f = fraction?.coerceIn(0f, 1f)
        val old = position
        if (f == old || (f != null && old != null && kotlin.math.abs(f - old) * width < 1f)) return
        position = f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val n = xs.size
        if (n < 2) return
        val w = width.toFloat()
        val pad = dp(4).toFloat()
        val h = height.toFloat() - pad
        fun x(i: Int) = xs[i] * w
        fun y(i: Int) = pad + h * (1 - 0.1f - ys[i] * 0.8f)
        area.reset()
        area.moveTo(0f, h + pad)
        for (i in 0 until n) area.lineTo(x(i), y(i))
        area.lineTo(w, h + pad)
        area.close()
        canvas.drawPath(area, fillPaint)
        // Обрізані лімітом ділянки — стовпчиками кольору нахилу.
        for (i in 0 until n - 1) if (clipped[i]) canvas.drawRect(x(i), y(i), x(i + 1), h + pad, clipPaint)
        val pos = position
        if (pos != null) {
            canvas.save()
            canvas.clipRect(0f, 0f, pos * w, h + pad)
            canvas.drawPath(area, donePaint)
            canvas.restore()
        }
        line.reset()
        line.moveTo(x(0), y(0))
        for (i in 1 until n) line.lineTo(x(i), y(i))
        canvas.drawPath(line, linePaint)
        if (pos != null) canvas.drawLine(pos * w, 0f, pos * w, h + pad, markerPaint)
    }

    private companion object {
        const val SAMPLES = 240
        const val MIN_SPAN_M = 20.0
    }
}
