package io.github.lakie.treadmill.app.ui

import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.BuiltInPrograms
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramChart
import io.github.lakie.treadmill.console.ProgramTargets

/**
 * «Програми» з лаунчера: ліворуч список, праворуч профіль цілей вибраної програми і «▶ Почати».
 * Старт — лише дотиком кнопки (`HumanTap`), далі відлік 3-2-1 показує доріжка, екран переходить
 * на «Тренування» з вкладкою «Програма».
 */
class ProgramsPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.horizontal(Gravity.NO_GRAVITY).apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val list = a.vertical()
    private val items = LinkedHashMap<Program, TextView>()
    private val title = a.label("", 34, Palette.TEXT, bold = true)
    private val about = a.label("", 24, Palette.TEXT_2)
    private val chart = ProgramChartView(a)
    private val limitNote = a.label("", 22, Palette.WARN)
    private val startNote = a.label("", 24, Palette.WARN)
    private val start = a.button("▶  Почати", 40, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 24) {}
    private var selected: Program = BuiltInPrograms.ALL.first()

    init {
        BuiltInPrograms.ALL.forEach { p ->
            val b = a.button("${p.name}\n${summary(p, rt.profiles.limits())}", 26, Palette.SURFACE_2, radiusDp = 20) { select(p) }.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(a.dp(24), a.dp(12), a.dp(16), a.dp(12))
                setLineSpacing(0f, 1.2f)
            }
            items[p] = b
            list.addView(b, lp(MATCH, a.dp(120)).apply { bottomMargin = a.dp(12) })
        }
        val scroll = ScrollView(a)
        scroll.addView(list)
        view.addView(scroll, lp(0, MATCH, 2f))
        view.space(a.dp(24))

        val details = a.vertical().apply {
            background = rounded(Palette.SURFACE, a.dp(20))
            setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24))
        }
        details.addView(title)
        details.addView(about, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val legend = a.horizontal()
        legend.addView(a.label("▇ швидкість", 22, Palette.SPEED))
        legend.space(a.dp(16))
        legend.addView(a.label("▇ нахил", 22, Palette.INCLINE))
        legend.fill()
        legend.addView(limitNote)
        details.addView(legend, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        details.addView(chart, lp(MATCH, 0, 1f).apply { topMargin = a.dp(8); bottomMargin = a.dp(16) })
        details.addView(a.label("Програма не зупиняє полотно: наприкінці заминка, далі — «Стоп» за вами.", 22, Palette.TEXT_3))
        val row = a.horizontal()
        row.addView(startNote, lp(0, WRAP, 1f))
        // Рух починається лише з дотику людини; дотик крізь чуже вікно поверх відкидається.
        start.onHumanTap(filterObscured = true) { tap -> Results.start(a, rt) { rt.startProgram(tap, selected) } }
        row.addView(start, lp(a.dp(320), a.dp(112)))
        details.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        view.addView(details, lp(0, MATCH, 3f))
    }

    /** Максимуми — після лімітів профілю, як на графіку. */
    private fun summary(p: Program, limits: io.github.lakie.treadmill.console.ProfileLimits): String {
        val speed = p.segments.maxOf { ProgramTargets.speed(it, limits) }
        val incline = p.segments.maxOf { ProgramTargets.incline(it, limits) }
        return "≈ ${p.estimatedSeconds / 60} хв · до ${Format.speed(speed)} км/год · до $incline %"
    }

    private fun select(p: Program) {
        selected = p
        onShow()
    }

    override fun onShow() {
        val profileLimits = rt.profiles.limits()
        items.forEach { (p, b) ->
            b.background = rounded(if (p == selected) Palette.SURFACE_3 else Palette.SURFACE_2, a.dp(20))
            b.text = "${p.name}\n${summary(p, profileLimits)}"
        }
        title.text = selected.name
        val limits = rt.profiles.limits()
        about.text = "${selected.description}\n${summary(selected, limits)} · сегментів: ${selected.segments.size}"
        chart.set(ProgramChart.bars(selected, limits), -1, null)
        val clipped = (limits.maxSpeedTenthsKmh?.let { it < selected.maxSpeedTenthsKmh } ?: false) ||
            (limits.maxInclinePercent?.let { it < selected.maxInclinePercent } ?: false)
        limitNote.text = if (clipped) "обрізано лімітами профілю" else ""
        render()
    }

    override fun render() {
        val t = rt.telemetry
        val status = rt.programs.status
        val canStart = t.link == LinkStatus.CONNECTED && t.belt == Belt.IDLE && !status.active
        start.alpha = if (canStart) 1f else 0.4f
        startNote.text = when {
            status.active -> "Уже йде програма «${status.program?.name}»"
            t.link != LinkStatus.CONNECTED -> "Немає зв'язку з доріжкою"
            rt.machine.keyHint() -> "Вставте ключ безпеки"
            t.belt != Belt.IDLE -> "Полотно рухається — програму можна почати після зупинки"
            else -> ""
        }
        startNote.visibility = if (startNote.text.isEmpty()) View.INVISIBLE else View.VISIBLE
    }
}
