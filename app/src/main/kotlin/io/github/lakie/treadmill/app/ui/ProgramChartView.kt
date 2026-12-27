package io.github.lakie.treadmill.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import io.github.lakie.treadmill.console.ProgramChart

/**
 * Профіль цілей програми: смуга на сегмент (ширина — тривалість, висота — швидкість), нахил —
 * заливкою знизу, поточний сегмент яскравіший, вертикальна позначка — де програма зараз.
 * Перемальовується лише коли змінились смуги чи позначка зсунулась на піксель.
 */
class ProgramChartView(context: Context) : View(context) {
    private var bars: List<ProgramChart.Bar> = emptyList()
    private var current = -1
    private var position: Float? = null

    private val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.SPEED }
    private val dimSpeedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Palette.SPEED and 0x00FFFFFF) or 0x66000000 }
    private val inclinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Palette.INCLINE and 0x00FFFFFF) or 0x99000000.toInt() }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.TEXT
        strokeWidth = context.dp(3).toFloat()
    }
    private val gridPaint = Paint().apply {
        color = Palette.LINE
        strokeWidth = 1f
    }

    /** @param position частка 0..1 або null — програма не йде (попередній перегляд). */
    fun set(bars: List<ProgramChart.Bar>, current: Int, position: Float?) {
        val moved = (position == null) != (this.position == null) ||
            (position != null && this.position != null && kotlin.math.abs(position - this.position!!) * width >= 1f)
        if (bars == this.bars && current == this.current && !moved) return
        this.bars = bars
        this.current = current
        this.position = position
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in 1..3) canvas.drawLine(0f, h * i / 4, w, h * i / 4, gridPaint)
        val gap = dp(2).toFloat()
        bars.forEachIndexed { i, b ->
            val l = b.start * w
            val r = maxOf(l + 1f, b.end * w - gap)
            val paint = if (current < 0 || i == current) speedPaint else dimSpeedPaint
            canvas.drawRect(l, h - b.speed * h, r, h, paint)
            canvas.drawRect(l, h - b.incline * h, r, h, inclinePaint)
        }
        position?.let { canvas.drawLine(it * w, 0f, it * w, h, markerPaint) }
    }
}
