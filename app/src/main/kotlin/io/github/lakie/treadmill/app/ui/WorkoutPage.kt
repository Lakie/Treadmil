package io.github.lakie.treadmill.app.ui

import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.ProgramChart
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramSegment
import io.github.lakie.treadmill.console.ProgramStatus
import io.github.lakie.treadmill.console.ProgramTargets
import io.github.lakie.treadmill.console.SegmentLength

/**
 * Центр A2 (6, A2): вкладки «Графік» / «Програма» і ряд другорядних — Нахил, Калорії,
 * Набір висоти, Темп. «Програма» — профіль цілей з позначкою, поточний і наступний сегмент,
 * «Продовжити» після паузи, «Завершити програму» (полотно їде далі).
 */
class WorkoutPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.vertical().apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val graph = GraphView(a)
    private val program = a.vertical()
    private val programTitle = a.label("", 30, Palette.TEXT, bold = true)
    private val programState = a.label("", 24, Palette.WARN)
    private val programChart = ProgramChartView(a)
    private val segmentNow = a.label("", 28, Palette.TEXT, bold = true)
    private val segmentNext = a.label("", 24, Palette.TEXT_2)
    private val programResume = a.button("Продовжити", 24, Palette.WARN, Palette.ON_WARN) {}.apply {
        onHumanTap(filterObscured = true) { tap -> Results.toast(a, rt.resumeProgram(tap)) }
    }
    private val programCancel = a.button("Завершити програму", 24, Palette.SURFACE_3) { rt.cancelProgram() }
    private val programNone = a.vertical(Gravity.CENTER)
    private var autoTabShown = false
    private var showGraph = true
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
        buildProgram()
        box.addView(program, flp(MATCH, MATCH))
        box.addView(programNone, flp(MATCH, MATCH))
        view.addView(box, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12); bottomMargin = a.dp(16) })
        val row = a.horizontal(Gravity.NO_GRAVITY)
        listOf(incline, calories, elevation, pace).forEachIndexed { i, s -> row.addView(s.view, lp(0, a.dp(120), 1f).apply { if (i > 0) leftMargin = a.dp(16) }) }
        view.addView(row)
        tab(true)
    }

    private fun buildProgram() {
        val head = a.horizontal()
        head.addView(programTitle)
        head.space(a.dp(24))
        head.addView(programState, lp(0, WRAP, 1f))
        head.addView(programResume, lp(WRAP, a.dp(64)))
        head.space(a.dp(12))
        head.addView(programCancel, lp(WRAP, a.dp(64)))
        program.addView(head)
        program.addView(programChart, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12); bottomMargin = a.dp(12) })
        program.addView(segmentNow)
        program.addView(segmentNext, lp(MATCH, WRAP).apply { topMargin = a.dp(4) })

        programNone.addView(a.label("Програму не запущено. Керуйте швидкістю й нахилом знизу або виберіть програму.", 26, Palette.TEXT_3).apply {
            gravity = Gravity.CENTER
        })
        programNone.addView(a.button("Програми", 26, Palette.SURFACE_3, radiusDp = 20) { shell.navigate(Page.PROGRAMS) }, lp(a.dp(280), a.dp(80)).apply { topMargin = a.dp(24) })
    }

    private fun tab(showGraph: Boolean) {
        this.showGraph = showGraph
        graph.visibility = if (showGraph) View.VISIBLE else View.GONE
        programVisibility()
        graphTab.background = rounded(if (showGraph) Palette.SURFACE_3 else Palette.SURFACE, a.dp(12))
        programTab.background = rounded(if (showGraph) Palette.SURFACE else Palette.SURFACE_3, a.dp(12))
    }

    override fun render() {
        val t = rt.telemetry
        val s = rt.programs.status
        // Програма почалась — вкладка «Програма» сама (один раз на програму); людина може перемкнути.
        if (s.active && !autoTabShown) {
            autoTabShown = true
            tab(false)
        } else if (!s.active && s.phase != ProgramPhase.FINISHED) {
            autoTabShown = false
        }
        if (!showGraph) {
            programVisibility()
            renderProgram(s)
        }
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

    private fun programVisibility() {
        val hasProgram = rt.programs.status.program != null
        program.visibility = if (!showGraph && hasProgram) View.VISIBLE else View.GONE
        programNone.visibility = if (!showGraph && !hasProgram) View.VISIBLE else View.GONE
    }

    private fun renderProgram(s: ProgramStatus) {
        val p = s.program ?: return
        programTitle.text = p.name
        programState.text = when (s.phase) {
            ProgramPhase.STARTING -> "Старт…"
            ProgramPhase.PAUSED, ProgramPhase.FINISHED -> s.message.orEmpty()
            else -> ""
        }
        programResume.visibility = if (s.phase == ProgramPhase.PAUSED) View.VISIBLE else View.GONE
        programCancel.visibility = if (s.active) View.VISIBLE else View.GONE
        val limits = rt.profiles.limits()
        programChart.set(ProgramChart.bars(p, limits), s.segmentIndex, if (s.phase == ProgramPhase.STARTING) null else ProgramChart.position(s))
        val seg = s.segment
        segmentNow.text = if (s.phase == ProgramPhase.FINISHED) {
            "Усі сегменти пройдено · полотно їде зі швидкістю заминки"
        } else if (seg != null) {
            "Сегмент ${s.segmentIndex + 1} з ${p.segments.size} · ${seg.kind.label} · " +
                "${Format.speed(s.targetSpeedTenthsKmh)} км/год · ${s.targetInclinePercent} % · залишилось ${remaining(seg, s.segmentRemaining)}"
        } else {
            ""
        }
        val next = p.segments.getOrNull(s.segmentIndex + 1)
        segmentNext.text = when {
            s.phase == ProgramPhase.FINISHED -> ""
            next != null -> "Далі: ${next.kind.label} · ${Format.speed(ProgramTargets.speed(next, limits))} км/год · ${ProgramTargets.incline(next, limits)} %"
            else -> "Останній сегмент — після нього програма відпустить керування, полотно не зупиниться"
        }
    }

    private fun remaining(seg: ProgramSegment, amount: Int): String = when (seg.length) {
        is SegmentLength.Time -> Format.duration(amount)
        is SegmentLength.Distance -> "$amount м"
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
