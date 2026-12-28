package io.github.lakie.treadmill.app.ui

import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.HeartRateSignal
import io.github.lakie.treadmill.console.ProgramChart
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramSegment
import io.github.lakie.treadmill.console.ProgramStatus
import io.github.lakie.treadmill.console.ProgramTargets
import io.github.lakie.treadmill.console.SegmentLength
import io.github.lakie.treadmill.console.ghost.GhostText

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

    // Бібліотека тренувань: попередження перед підвищенням, утримане підвищення, пульс, полегшення.
    private val libraryRow = a.horizontal()
    private val libraryText = a.label("", 24, Palette.WARN)
    private val confirmUp = a.button("Підвищити", 24, Palette.PRIMARY, Palette.ON_PRIMARY) {}.apply {
        onHumanTap(filterObscured = true) { tap -> Results.toast(a, rt.confirmIncrease(tap)) }
    }
    private val declineUp = a.button("Відмовитися", 24, Palette.SURFACE_3) {}.apply {
        onHumanTap(filterObscured = true) { tap -> rt.declineIncrease(tap, reduce = false) }
    }
    private val reduceUp = a.button("Зменшити", 24, Palette.SURFACE_3) {}.apply {
        onHumanTap(filterObscured = true) { tap -> rt.declineIncrease(tap, reduce = true) }
    }
    private val resumeEased = a.button("Продовжити полегшено", 24, Palette.SURFACE_3) {}.apply {
        onHumanTap(filterObscured = true) { tap -> Results.toast(a, rt.resumeProgramEased(tap)) }
    }
    private val cooldown = a.button("Легка заминка", 24, Palette.SURFACE_3) {}.apply {
        onHumanTap(filterObscured = true) { tap -> Results.toast(a, rt.cooldownProgram(tap)) }
    }
    private val programNone = a.vertical(Gravity.CENTER)
    // Без програми: «Програму не запущено», «Вибрано: … — натисніть «Почати»» або «Вільне тренування».
    private val noneText = a.label("", 26, Palette.TEXT_3).apply { gravity = Gravity.CENTER }
    private val noneHint = a.label("", 22, Palette.WARN).apply { gravity = Gravity.CENTER }
    private val noneStart = a.button("▶  Почати", 30, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 24) {}.apply {
        onHumanTap(filterObscured = true) { tap ->
            rt.programChoice?.let { ProgramChoiceDialog.startChosen(a, rt, shell, tap, it) }
        }
    }
    /** Режим поруч із вкладками: «Вільне тренування» після ручного старту, «Вибрано: …» до старту. */
    private val modeLabel = a.label("", 24, Palette.TEXT, bold = true)
    private var autoChoiceShown: Any? = null
    private var autoTabShown = false
    private var showGraph = true
    private val graphTab = a.button("Графік", 24) { tab(true) }
    private val programTab = a.button("Програма", 24) { tab(false) }
    private val incline = Secondary("Нахил", "%")
    private val calories = Secondary("Калорії", "ккал")
    private val elevation = Secondary("Набір висоти", "м")
    private val pace = Secondary("Темп", "хв/км")

    // Ghost Runner (docs/dev/ghost-runner.md): лише відображення — «Привид: +35 м попереду» і смужка.
    private val ghostRow = a.horizontal()
    private val ghostText = a.label("", 26, Palette.TEXT_2, bold = true)
    private val ghostBar = GhostBar(a)
    private val ghostChoose = GhostChooser.button(a, rt) { null }

    init {
        ghostRow.addView(ghostText, lp(a.dp(460), WRAP))
        ghostRow.addView(ghostBar, lp(0, a.dp(28), 1f))
        ghostRow.space(a.dp(16))
        ghostRow.addView(ghostChoose, lp(WRAP, a.dp(64)))
        view.addView(ghostRow, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
        val tabs = a.horizontal()
        tabs.addView(graphTab, lp(a.dp(200), a.dp(64)))
        tabs.space(a.dp(8))
        tabs.addView(programTab, lp(a.dp(200), a.dp(64)))
        tabs.space(a.dp(24))
        tabs.addView(modeLabel)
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
        libraryRow.addView(libraryText, lp(0, WRAP, 1f))
        for (b in listOf(confirmUp, declineUp, reduceUp, resumeEased, cooldown)) {
            libraryRow.addView(b, lp(WRAP, a.dp(64)).apply { leftMargin = a.dp(8) })
        }
        program.addView(libraryRow, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        program.addView(programChart, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12); bottomMargin = a.dp(12) })
        program.addView(segmentNow)
        program.addView(segmentNext, lp(MATCH, WRAP).apply { topMargin = a.dp(4) })

        programNone.addView(noneText, lp(MATCH, WRAP))
        programNone.addView(noneHint, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        programNone.addView(noneStart, lp(a.dp(420), a.dp(88)).apply { topMargin = a.dp(16) })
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
        // Вибрали програму й прийшли сюди до старту — одразу вкладка «Програма» з «Почати».
        val choice = rt.programChoice
        if (choice != null && !s.active && !rt.recorder.isActive && autoChoiceShown != choice) {
            autoChoiceShown = choice
            tab(false)
        }
        renderMode(s)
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
        renderGhost()
    }

    /** Підпис режиму і вміст «без програми» — кожен кадр (дешево: лише тексти). */
    private fun renderMode(s: ProgramStatus) {
        val t = rt.telemetry
        val choice = rt.programChoice
        val moving = t.belt == io.github.lakie.treadmill.console.Belt.MOVING || t.belt == io.github.lakie.treadmill.console.Belt.COUNTDOWN
        val free = s.program == null && !rt.routes.status.active && t.automaticSource == null && (rt.recorder.isActive || moving)
        modeLabel.text = when {
            free -> "Вільне тренування"
            choice != null && s.program == null -> "Вибрано: ${choice.title}"
            else -> ""
        }
        noneText.text = when {
            choice != null -> "Вибрано: ${choice.title} — натисніть «Почати»"
            free -> "Вільне тренування. Швидкість і нахил — знизу; програму можна почати після зупинки полотна."
            else -> "Програму не запущено. Керуйте швидкістю й нахилом знизу або виберіть програму."
        }
        noneStart.visibility = if (choice != null) View.VISIBLE else View.GONE
        if (choice != null) noneStart.text = "▶  Почати «${choice.title}»"
        // Заздалегідь, текстом: чому зараз не почати (полотно їде — RESULT_NOT_IDLE рушія).
        val blocked = choice?.let { ProgramChoiceDialog.blocker(rt) }
        noneHint.text = blocked.orEmpty()
        noneHint.visibility = if (blocked != null) View.VISIBLE else View.GONE
        noneStart.alpha = if (blocked == null) 1f else 0.4f
    }

    private fun renderGhost() {
        val g = rt.ghost.status
        val recording = rt.recorder.isActive
        ghostChoose.visibility = if (recording) View.GONE else View.VISIBLE
        ghostChoose.text = GhostChooser.buttonText(rt)
        ghostBar.visibility = if (g != null) View.VISIBLE else View.INVISIBLE
        ghostBar.set(g)
        ghostText.text = g?.let(GhostText::line) ?: if (recording) "" else "Змагання з собою: обери привида перед стартом"
        ghostText.setTextColor(if (g != null && GhostText.ahead(g)) Palette.PRIMARY else Palette.TEXT_2)
        ghostRow.visibility = if (recording && g == null) View.GONE else View.VISIBLE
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
        renderLibrary(s)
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

    /** Рядок бібліотеки тренувань: усі дії — лише дотиком, жодна не зупиняє полотно. */
    private fun renderLibrary(s: ProgramStatus) {
        val up = s.upcoming
        val held = s.held
        val hrLost = s.heartRate == HeartRateSignal.LOST
        libraryText.text = when {
            held != null -> "Підвищення до ${Format.speed(held.speedTenthsKmh)} км/год · ${held.inclinePercent} % чекає «Підвищити»" +
                if (hrLost) " — немає сигналу пульсу" else ""
            up != null -> "Через ${up.secondsLeft} с: ${Format.speed(up.speedTenthsKmh)} км/год · ${up.inclinePercent} %" +
                if (up.needsConfirm) " — лише після «Підвищити»" else ""
            hrLost -> "Немає сигналу пульсу — навантаження не підвищується, керуйте за відчуттям"
            s.heartRate == HeartRateSignal.HIGH -> "Пульс вище вашої зони — зменште швидкість"
            s.heartRate == HeartRateSignal.LOW -> "Пульс нижче вашої зони — можна трохи додати, якщо комфортно"
            else -> ""
        }
        val running = s.phase == ProgramPhase.RUNNING
        confirmUp.visibility = if (running && (held != null || up?.needsConfirm == true)) View.VISIBLE else View.GONE
        declineUp.visibility = if (running && up != null) View.VISIBLE else View.GONE
        reduceUp.visibility = if (running && up != null) View.VISIBLE else View.GONE
        resumeEased.visibility = if (s.phase == ProgramPhase.PAUSED && s.program?.ramp != null) View.VISIBLE else View.GONE
        val p = s.program
        val hasCooldownAhead = p != null && (s.segmentIndex + 1..p.segments.lastIndex).any { p.segments[it].kind == SegmentKind.COOLDOWN }
        cooldown.visibility = if (s.active && s.phase != ProgramPhase.STARTING && hasCooldownAhead) View.VISIBLE else View.GONE
        libraryRow.visibility = if (libraryText.text.isEmpty() && listOf(confirmUp, declineUp, reduceUp, resumeEased, cooldown).all { it.visibility == View.GONE }) View.GONE else View.VISIBLE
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
