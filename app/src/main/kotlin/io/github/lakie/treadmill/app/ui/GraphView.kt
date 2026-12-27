package io.github.lakie.treadmill.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import io.github.lakie.treadmill.console.GraphData
import io.github.lakie.treadmill.console.Sample

/**
 * Графік швидкості (лінія кольору швидкості) і нахилу (заливка кольору нахилу) за все
 * тренування. Перемальовується не частіше ніж раз на 2 с (критерій 60 fps на RK3368).
 */
class GraphView(context: Context) : View(context) {
    private var series = GraphData.Series(emptyList(), emptyList())
    private var lastBuilt = 0L
    private val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.SPEED
        style = Paint.Style.STROKE
        strokeWidth = context.dp(4).toFloat()
        strokeJoin = Paint.Join.ROUND
    }
    private val inclinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (Palette.INCLINE and 0x00FFFFFF) or 0x55000000
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint().apply {
        color = Palette.LINE
        strokeWidth = 1f
    }
    private val path = Path()

    /** @param force перемалювати одразу (новий набір даних, напр. деталі історії). */
    fun setSamples(samples: List<Sample>, force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastBuilt < REDRAW_MS && series.speed.isNotEmpty()) return
        lastBuilt = now
        series = GraphData.build(samples)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in 1..3) canvas.drawLine(0f, h * i / 4, w, h * i / 4, gridPaint)
        val n = series.speed.size
        if (n < 2) return
        val dx = w / (n - 1)
        path.reset()
        path.moveTo(0f, h)
        series.incline.forEachIndexed { i, v -> path.lineTo(i * dx, h - v * h) }
        path.lineTo(w, h)
        path.close()
        canvas.drawPath(path, inclinePaint)
        path.reset()
        series.speed.forEachIndexed { i, v ->
            val y = h - v * (h - speedPaint.strokeWidth) - speedPaint.strokeWidth / 2
            if (i == 0) path.moveTo(0f, y) else path.lineTo(i * dx, y)
        }
        canvas.drawPath(path, speedPaint)
    }

    private companion object {
        const val REDRAW_MS = 2_000L
    }
}
