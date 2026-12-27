package io.github.lakie.treadmill.app.ui

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.github.lakie.treadmill.console.Format

/**
 * Центр A2 (6, A2): вкладки «Графік» / «Програма» і ряд другорядних — Нахил, Калорії,
 * Набір висоти, Темп. Програми у v1 немає (рушій програм — окремий етап).
 */
class WorkoutPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.vertical().apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val graph = GraphView(a)
    private val program = a.label("Програми — у наступній версії. Зараз керуйте швидкістю й нахилом знизу або на панелі доріжки.", 28, Palette.TEXT_3).apply {
        gravity = Gravity.CENTER
    }
    private val graphTab = a.button("Графік", 24) { tab(true) }
    private val programTab = a.button("Програма", 24) { tab(false) }
    private val incline = Secondary("Нахил", "%")
    private val calories = Secondary("Калорії", "ккал")
    private val elevation = Secondary("Набір висоти", "м")
    private val pace = Secondary("Темп", "хв/км")

    init {
        val tabs = a.horizontal()
        tabs.addView(graphTab, lp(a.dp(200), a.dp(64)))
        tabs.space(a.dp(8))
        tabs.addView(programTab, lp(a.dp(200), a.dp(64)))
        tabs.fill()
        tabs.addView(a.label("— швидкість", 22, Palette.SPEED))
        tabs.space(a.dp(16))
        tabs.addView(a.label("▇ нахил", 22, Palette.INCLINE))
        view.addView(tabs)
        val box = FrameLayout(a).apply {
            background = rounded(Palette.SURFACE, a.dp(20))
            setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(16))
        }
        box.addView(graph, flp(MATCH, MATCH))
        box.addView(program, flp(MATCH, MATCH))
        view.addView(box, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12); bottomMargin = a.dp(16) })
        val row = a.horizontal(Gravity.NO_GRAVITY)
        listOf(incline, calories, elevation, pace).forEachIndexed { i, s -> row.addView(s.view, lp(0, a.dp(120), 1f).apply { if (i > 0) leftMargin = a.dp(16) }) }
        view.addView(row)
        tab(true)
    }

    private fun tab(showGraph: Boolean) {
        graph.visibility = if (showGraph) View.VISIBLE else View.GONE
        program.visibility = if (showGraph) View.GONE else View.VISIBLE
        graphTab.background = rounded(if (showGraph) Palette.SURFACE_3 else Palette.SURFACE, a.dp(12))
        programTab.background = rounded(if (showGraph) Palette.SURFACE else Palette.SURFACE_3, a.dp(12))
    }

    override fun render() {
        val t = rt.telemetry
        graph.setSamples(rt.recorder.currentSamples())
        val fade = if (t.link == io.github.lakie.treadmill.console.LinkStatus.CONNECTED) 1f else 0.4f
        incline.set(t.inclinePercent.toString(), fade)
        calories.set(t.caloriesKcal.toString(), fade)
        elevation.set(rt.recorder.liveElevationMeters().toString(), fade)
        pace.set(Format.pace(t.speedTenthsKmh), fade)
    }

    override fun onShow() {
        graph.setSamples(rt.recorder.currentSamples(), force = true)
    }

    private inner class Secondary(title: String, unit: String) {
        val view: LinearLayout = a.vertical(Gravity.CENTER_VERTICAL).apply {
            background = rounded(Palette.SURFACE, a.dp(20))
            setPadding(a.dp(20), a.dp(8), a.dp(12), a.dp(8))
        }
        private val value = a.label("—", 40, Palette.TEXT, bold = true)

        init {
            view.addView(a.label(title, 22, Palette.TEXT_2))
            val r = a.horizontal(Gravity.BOTTOM)
            r.addView(value)
            r.space(a.dp(8))
            r.addView(a.label(unit, 20, Palette.TEXT_3))
            view.addView(r)
        }

        fun set(v: String, alpha: Float) {
            value.text = v
            value.alpha = alpha
        }
    }
}
