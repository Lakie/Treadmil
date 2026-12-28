package io.github.lakie.treadmill.app.ui

import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.lakie.treadmill.app.console.PendingSurvey
import io.github.lakie.treadmill.app.console.ProgramChoice
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.BuiltInPrograms
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramChart
import io.github.lakie.treadmill.console.ProgramTargets
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.library.Category
import io.github.lakie.treadmill.console.library.Feedback
import io.github.lakie.treadmill.console.library.LibraryRun
import io.github.lakie.treadmill.console.library.Level
import io.github.lakie.treadmill.console.library.Origin
import io.github.lakie.treadmill.console.library.PersonalSpeeds
import io.github.lakie.treadmill.console.library.Plan
import io.github.lakie.treadmill.console.library.PlanCatalog
import io.github.lakie.treadmill.console.library.PlanLogic
import io.github.lakie.treadmill.console.library.PlanRef
import io.github.lakie.treadmill.console.library.Recommender
import io.github.lakie.treadmill.console.library.Resolution
import io.github.lakie.treadmill.console.library.SpeedRange
import io.github.lakie.treadmill.console.library.SpeedRef
import io.github.lakie.treadmill.console.library.SpeedTarget
import io.github.lakie.treadmill.console.library.Workout
import io.github.lakie.treadmill.console.library.WorkoutCatalog
import io.github.lakie.treadmill.console.library.WorkoutResolver
import io.github.lakie.treadmill.console.library.WorkoutSegment
import io.github.lakie.treadmill.console.library.WorkoutStep

/**
 * «Програми» з лаунчера — бібліотека тренувань (`docs/programs/workout-library.md`):
 * - «Каталог»: категорії з фільтром рівня, картка тренування (профілі швидкості й нахилу окремо,
 *   рівень, час, інтенсивність, інтервали, полегшення, безпека), підтвердження швидкостей і «▶ Почати»;
 *   «Класичні» — чотири вбудовані програми з фіксованими швидкостями, як і раніше;
 * - «Плани»: A–E, прогрес профілю, наступне заняття (лише пропозиція), повтор і відкат;
 * - «Мої швидкості»: E, W, B і рівень досвіду; J, M, H, T — при виборі тренування.
 * Старт — лише дотиком кнопки (`HumanTap`) після підтвердження збережених швидкостей.
 */
class ProgramsPage(shell: Shell) : PageView(shell) {
    private enum class Tab(val label: String) { CATALOG("Каталог"), PLANS("Плани"), SPEEDS("Мої швидкості") }

    private val a = activity
    override val view: LinearLayout = a.vertical().apply { setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(12)) }
    private val tabs = LinkedHashMap<Tab, TextView>()
    private val levels = LinkedHashMap<Level?, TextView>()
    private val left = a.vertical()
    private val right = a.vertical().apply {
        background = rounded(Palette.SURFACE, a.dp(20))
        setPadding(a.dp(28), a.dp(20), a.dp(28), a.dp(20))
    }
    private val rightScroll = ScrollView(a)
    private val startNote = a.label("", 22, Palette.WARN)
    private var startButton: TextView? = null

    private var tab = Tab.CATALOG
    private var levelFilter: Level? = null
    /** null — «Рекомендовано»; [CLASSIC] — вбудовані програми. */
    private var category: Any? = null
    private var workout: Workout? = null
    private var classic: Program? = null
    private var planContext: PlanRef? = null
    private var choice: SpeedRef? = null
    private var confirming = false
    private val draft = LinkedHashMap<SpeedRef, Int?>()
    private var plan: Plan = PlanCatalog.A

    private var shownSurvey: PendingSurvey? = null
    private val surveyListener: (PendingSurvey) -> Unit = { s -> showSurvey(s) }

    init {
        val top = a.horizontal()
        for (t in Tab.entries) {
            val b = a.button(t.label, 24, Palette.SURFACE_2, radiusDp = 16) { switchTab(t) }
            tabs[t] = b
            top.addView(b, lp(WRAP, a.dp(64)).apply { rightMargin = a.dp(8) })
        }
        top.fill()
        top.addView(a.label("Рівень:", 22, Palette.TEXT_2))
        top.space(a.dp(8))
        val levelChoices: List<Level?> = listOf(null) + Level.entries
        for (l in levelChoices) {
            val b = a.button(l?.name ?: "усі", 22, Palette.SURFACE_2, radiusDp = 16) {
                levelFilter = l
                rebuild()
            }
            levels[l] = b
            top.addView(b, lp(WRAP, a.dp(64)).apply { leftMargin = a.dp(4) })
        }
        view.addView(top)

        val body = a.horizontal(Gravity.NO_GRAVITY)
        val leftScroll = ScrollView(a)
        leftScroll.addView(left)
        body.addView(leftScroll, lp(0, MATCH, 2f))
        body.space(a.dp(20))
        rightScroll.addView(right)
        body.addView(rightScroll, lp(0, MATCH, 3f))
        view.addView(body, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12) })

        rt.workouts.addSurveyListener(surveyListener)
    }

    override fun onShow() {
        rebuild()
        rt.workouts.pendingSurvey?.let(::showSurvey)
    }

    override fun render() {
        val b = startButton ?: return
        val t = rt.telemetry
        val status = rt.programs.status
        val canStart = t.link == LinkStatus.CONNECTED && t.belt == Belt.IDLE && !status.active
        b.alpha = if (canStart && startBlocker() == null) 1f else 0.4f
        startNote.text = startBlocker() ?: when {
            status.active -> "Уже йде програма «${status.program?.name}»"
            t.link != LinkStatus.CONNECTED -> "Немає зв'язку з доріжкою"
            rt.machine.keyHint() -> "Вставте ключ безпеки"
            t.belt != Belt.IDLE -> "Полотно рухається — почати можна після зупинки"
            else -> ""
        }
    }

    private fun switchTab(t: Tab) {
        tab = t
        confirming = false
        rebuild()
    }

    // ------------------------------------------------------------------ Побудова

    private fun rebuild() {
        tabs.forEach { (t, b) -> b.background = rounded(if (t == tab) Palette.SURFACE_3 else Palette.SURFACE_2, a.dp(16)) }
        levels.forEach { (l, b) ->
            b.background = rounded(if (l == levelFilter) Palette.SURFACE_3 else Palette.SURFACE_2, a.dp(16))
            b.visibility = if (tab == Tab.CATALOG) View.VISIBLE else View.GONE
        }
        left.removeAllViews()
        right.removeAllViews()
        startButton = null
        when (tab) {
            Tab.CATALOG -> {
                buildCatalog()
                when {
                    classic != null -> buildClassic(classic!!)
                    confirming && workout != null -> buildConfirm(workout!!)
                    workout != null -> buildCard(workout!!)
                    else -> right.addView(a.label("Оберіть тренування ліворуч.", 24, Palette.TEXT_3))
                }
            }
            Tab.PLANS -> {
                buildPlanList()
                buildPlan(plan)
            }
            Tab.SPEEDS -> buildSpeeds()
        }
        render()
    }

    private fun buildCatalog() {
        val chips = a.horizontal()
        fun chip(text: String, key: Any?) {
            val b = a.button(text, 22, if (category == key) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 16) {
                category = key
                rebuild()
            }
            chips.addView(b, lp(WRAP, a.dp(64)).apply { rightMargin = a.dp(8) })
        }
        chip("Рекомендовано", null)
        Category.entries.filter { it != Category.PLANS }.forEach { chip(it.uk, it) }
        chip("Класичні", CLASSIC)
        val scroll = HorizontalScrollView(a)
        scroll.addView(chips)
        left.addView(scroll, lp(MATCH, WRAP))

        val limits = rt.profiles.limits()
        when (val c = category) {
            CLASSIC -> BuiltInPrograms.ALL.forEach { p -> left.addView(item(p.name, classicSummary(p, limits), p == classic) { selectClassic(p) }, itemLp()) }
            else -> {
                val list = if (c is Category) {
                    WorkoutCatalog.browse(c, levelFilter)
                } else {
                    val level = rt.workouts.library.settings(rt.profile().id).level
                    left.addView(
                        a.label(
                            if (level == null || level == Level.L0) "Рівень невідомий або L0 — почніть з «Перших кроків» і Плану A." else "Ваш рівень: ${level.name}. Високі нахили, HIIT і 4×4 — лише вибором у категоріях.",
                            22, Palette.TEXT_2,
                        ),
                        lp(MATCH, WRAP).apply { topMargin = a.dp(12) },
                    )
                    Recommender.suggest(level).workouts.filter { levelFilter == null || it.level <= levelFilter!! }
                }
                if (list.isEmpty()) left.addView(a.label("Немає тренувань цього рівня.", 22, Palette.TEXT_3), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
                list.forEach { w -> left.addView(item(w.nameUk, summary(w), w == workout && classic == null) { selectWorkout(w, null) }, itemLp()) }
            }
        }
    }

    private fun itemLp() = lp(MATCH, a.dp(104)).apply { topMargin = a.dp(10) }

    private fun item(title: String, sub: String, selected: Boolean, onClick: () -> Unit): TextView =
        a.button("$title\n$sub", 24, if (selected) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 20, onClick = onClick).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(a.dp(20), a.dp(8), a.dp(16), a.dp(8))
            setLineSpacing(0f, 1.15f)
        }

    private fun summary(w: Workout): String {
        val lvl = if (w.maxLevel != w.level) "${w.level.name}–${w.maxLevel.name}" else w.level.name
        val incline = if (w.maxInclinePct > 0) " · до ${w.maxInclinePct} %" else ""
        return "$lvl · ${w.totalSeconds / 60} хв · ${w.category.uk}$incline${if (w.planOnly) " · з плану" else ""}"
    }

    private fun selectWorkout(w: Workout, context: PlanRef?) {
        workout = w
        classic = null
        planContext = context
        choice = w.workChoice.firstOrNull()
        confirming = false
        rt.programChoice = ProgramChoice.Library(w, choice, context)
        rebuild()
        rightScroll.scrollTo(0, 0)
    }

    /**
     * Відкрити підтвердження швидкостей вибраного тренування (плитка головного екрана, «Почати»
     * з «Тренування» чи з вибору на «Старт», коли якоїсь швидкості не задано). Нічого не шле:
     * старт — лише «▶ Підтвердити й почати» на цьому екрані.
     */
    fun openConfirm(c: ProgramChoice) {
        tab = Tab.CATALOG
        if (c is ProgramChoice.Classic) return selectClassic(c.program)
        val lib = c as ProgramChoice.Library
        selectWorkout(lib.workout, lib.plan)
        lib.choice?.takeIf { it in lib.workout.workChoice }?.let { choice = it; rt.programChoice = lib }
        val saved = rt.workouts.library.settings(rt.profile().id).speeds
        draft.clear()
        for (r in WorkoutResolver.refsFor(lib.workout, choice)) draft[r] = saved.orExample(r)
        confirming = true
        rebuild()
        rightScroll.scrollTo(0, 0)
    }

    private fun selectClassic(p: Program) {
        classic = p
        workout = null
        planContext = null
        rt.programChoice = ProgramChoice.Classic(p)
        rebuild()
    }

    // ------------------------------------------------------------------ Картка тренування

    /** Швидкості для попереднього перегляду графіка: збережені, приклади, решта — орієнтовні. */
    private fun previewSpeeds(saved: PersonalSpeeds): PersonalSpeeds =
        PersonalSpeeds(SpeedRef.entries.associateWith { saved.orExample(it) ?: PREVIEW_TENTHS.getValue(it) })

    private fun buildCard(w: Workout) {
        val settings = rt.workouts.library.settings(rt.profile().id)
        val limits = rt.profiles.limits()
        planContext?.let { ref ->
            val p = PlanCatalog.byId(ref.planId)
            val stage = p?.track(ref.trackId)?.stages?.getOrNull(ref.stageIndex)
            right.addView(a.label("З плану: ${p?.letter} «${p?.nameUk}» · етап ${stage?.code} · заняття ${ref.sessionIndex + 1}", 22, Palette.PRIMARY))
        }
        right.addView(a.label(w.nameUk, 34, Palette.TEXT, bold = true), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        val lvl = if (w.maxLevel != w.level) "${w.level.name}–${w.maxLevel.name}" else w.level.name
        val origin = when (w.origin) {
            Origin.PRODUCT_TEMPLATE -> "авторський шаблон"
            Origin.PROTOCOL -> "відомий протокол"
            Origin.ADAPTED -> "домашня адаптація протоколу"
        }
        right.addView(
            a.label("${w.nameEn} · рівень $lvl (${w.level.uk}) · ${Format.duration(w.totalSeconds)} · ${w.category.uk} · $origin", 22, Palette.TEXT_2),
            lp(MATCH, WRAP).apply { topMargin = a.dp(4) },
        )
        if (w.goal.isNotEmpty()) right.addView(a.label("Мета: ${w.goal}", 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })

        if (w.workChoice.isNotEmpty()) {
            val row = a.horizontal()
            row.addView(a.label("Робоча частина:", 22, Palette.TEXT_2))
            for (ref in w.workChoice) {
                row.addView(
                    a.button("${ref.name} — ${ref.uk}", 22, if (choice == ref) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 16) {
                        choice = ref
                        rt.programChoice = ProgramChoice.Library(w, ref, planContext)
                        rebuild()
                    },
                    lp(WRAP, a.dp(64)).apply { leftMargin = a.dp(8) },
                )
            }
            right.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        }

        // Профілі швидкості й нахилу — окремо (розділ 7.1).
        val preview = WorkoutResolver.resolve(w, previewSpeeds(settings.speeds), limits, choice) as? Resolution.Ready
        if (preview != null) {
            val bars = ProgramChart.bars(preview.program, limits)
            right.addView(a.label("▇ Швидкість (за вашими E/W/B…; J, M, H, T без значення — орієнтовно)", 22, Palette.SPEED), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
            right.addView(ProgramChartView(a).apply { set(bars.map { it.copy(incline = 0f) }, -1, null) }, lp(MATCH, a.dp(110)).apply { topMargin = a.dp(4) })
            right.addView(a.label("▇ Нахил, до ${preview.program.maxInclinePercent} %", 22, Palette.INCLINE), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
            right.addView(ProgramChartView(a).apply { set(bars.map { it.copy(speed = 0f) }, -1, null) }, lp(MATCH, a.dp(80)).apply { topMargin = a.dp(4) })
        }

        right.addView(a.label("Інтервали", 24, Palette.TEXT, bold = true), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        right.addView(a.label(w.steps.joinToString("  ·  ") { stepText(it) }, 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })

        right.addView(a.label("Інтенсивність (за відчуттям, RPE 0–10)", 24, Palette.TEXT, bold = true), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        val refs = WorkoutResolver.refsFor(w, choice)
        val intensity = refs.joinToString("\n") { r -> "${r.name} — ${r.uk}: RPE ${r.rpe}, ${r.talk}; ваша швидкість ${settings.speeds[r]?.let { Format.speed(it) + " км/год" } ?: "не задана"}" } +
            w.segments.mapNotNull { it.speed as? SpeedTarget.Fixed }.distinct().joinToString("") { "\nФіксовано: ${WorkoutResolver.fixedLabel(it)}" }
        right.addView(a.label(intensity, 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })

        right.addView(a.label("Полегшення", 24, Palette.TEXT, bold = true), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        right.addView(a.label(EASING, 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        if (w.note.isNotEmpty()) right.addView(a.label(w.note, 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })

        val real = WorkoutResolver.resolve(w, settings.speeds, limits, choice, settings.hrZone)
        if (real is Resolution.Ready) {
            if (real.originalUnavailable) right.addView(a.label("Оригінал недоступний на цій доріжці — буде адаптований варіант.", 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
            if (real.adaptations.isNotEmpty()) {
                right.addView(a.label("Адаптовано лімітами: " + real.adaptations.map { it.text }.distinct().joinToString("; "), 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
            }
            if (real.rampWarnings.isNotEmpty()) {
                right.addView(a.label("Плавний розгін: " + real.rampWarnings.joinToString("; ") + ". Розгляньте довший, менш інтенсивний шаблон.", 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
            }
        }
        if (w.level >= Level.L4 || w.maxInclinePct >= 9) {
            right.addView(a.label("Високе навантаження: не для першого запуску й не для новачків. Рішення — лише ваше.", 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        }

        right.addView(a.label(SAFETY, 22, Palette.TEXT_3), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })

        val row = a.horizontal()
        row.addView(a.button("Мої швидкості", 24, Palette.SURFACE_3, radiusDp = 20) { switchTab(Tab.SPEEDS) }, lp(WRAP, a.dp(80)))
        row.fill()
        row.addView(
            a.button("Далі: перевірити швидкості", 26, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 24) {
                draft.clear()
                for (r in WorkoutResolver.refsFor(w, choice)) draft[r] = settings.speeds.orExample(r)
                confirming = true
                rebuild()
                rightScroll.scrollTo(0, 0)
            },
            lp(WRAP, a.dp(88)),
        )
        right.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
    }

    private fun stepText(s: WorkoutStep): String = when (s) {
        is WorkoutStep.One -> segText(s.segment)
        is WorkoutStep.Repeat -> "[" + s.steps.joinToString(", ") { stepText(it) } + "] × ${s.times}"
    }

    private fun segText(s: WorkoutSegment): String {
        val speed = when (val t = s.speed) {
            is SpeedTarget.Ref -> t.ref.name
            is SpeedTarget.Fixed -> Format.speed(t.tenths) + " км/год"
        }
        val incline = if (s.inclinePct > 0) " ${s.inclinePct} %" else ""
        val prefix = when (s.type) {
            SegmentKind.WARMUP -> "розминка "
            SegmentKind.COOLDOWN -> "заминка "
            else -> ""
        }
        return "$prefix$speed ${Format.duration(s.durationSec)}$incline"
    }

    // ------------------------------------------------------------------ Підтвердження й старт

    private fun buildConfirm(w: Workout) {
        val range = SpeedRange.of(rt.profiles.limits())
        right.addView(a.label("Перед стартом: «${w.nameUk}»", 32, Palette.TEXT, bold = true))
        right.addView(
            a.label("Перевірте свої швидкості — вони збережуться для профілю. Усе обрізається лімітами профілю й доріжки (${Format.speed(range.minTenths)}–${Format.speed(range.maxTenths)} км/год).", 22, Palette.TEXT_2),
            lp(MATCH, WRAP).apply { topMargin = a.dp(8) },
        )
        if (w.level == Level.L0) {
            right.addView(a.label("L0: старт на E при 0 %. Підвищення — лише після вашого «Підвищити»; без нього швидкість не росте.", 22, Palette.PRIMARY), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        }
        for ((ref, value) in draft.entries.toList()) {
            val row = a.horizontal()
            val text = a.label("${ref.name} — ${ref.uk}\nRPE ${ref.rpe}, ${ref.talk}", 22, Palette.TEXT_2)
            row.addView(text, lp(0, WRAP, 1f))
            val shown = a.label(value?.let { Format.speed(it) + " км/год" } ?: "не задано", 30, if (value == null) Palette.WARN else Palette.SPEED, bold = true)
            row.addView(a.button("−", 32, Palette.SURFACE_3) { nudge(ref, -1, range) }, lp(a.dp(80), a.dp(72)))
            row.addView(shown.apply { gravity = Gravity.CENTER }, lp(a.dp(220), WRAP))
            row.addView(a.button("+", 32, Palette.SURFACE_3) { nudge(ref, +1, range) }, lp(a.dp(80), a.dp(72)))
            right.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        }
        w.segments.mapNotNull { it.speed as? SpeedTarget.Fixed }.distinct().forEach {
            right.addView(a.label("Фіксовано: ${WorkoutResolver.fixedLabel(it)}", 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        }
        right.addView(a.label(SAFETY, 22, Palette.TEXT_3), lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        right.addView(startNote, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val row = a.horizontal()
        row.addView(a.button("Назад", 24, Palette.SURFACE_3, radiusDp = 20) { confirming = false; rebuild() }, lp(WRAP, a.dp(88)))
        row.fill()
        val start = a.button("▶  Підтвердити й почати", 32, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 24) {}
        // Рух починається лише з дотику людини; дотик крізь чуже вікно поверх відкидається.
        start.onHumanTap(filterObscured = true) { tap -> startConfirmed(tap, w, range) }
        startButton = start
        row.addView(GhostChooser.button(a, rt) { WorkoutResolver.PROGRAM_ID_PREFIX + w.id }, lp(WRAP, a.dp(88)).apply { rightMargin = a.dp(16) })
        row.addView(start, lp(a.dp(420), a.dp(104)))
        right.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
    }

    private fun nudge(ref: SpeedRef, sign: Int, range: SpeedRange) {
        val base = draft[ref] ?: draft[SpeedRef.W] ?: rt.workouts.library.settings(rt.profile().id).speeds.orExample(SpeedRef.W) ?: range.minTenths
        draft[ref] = range.clamp(if (draft[ref] == null) base else base + sign * SPEED_STEP)
        rebuild()
    }

    private fun startBlocker(): String? {
        if (!confirming || tab != Tab.CATALOG) return null
        val missing = draft.filterValues { it == null }.keys
        return if (missing.isEmpty()) null else "Задайте швидкість: ${missing.joinToString { it.name }}"
    }

    private fun startConfirmed(tap: HumanTap, w: Workout, range: SpeedRange) {
        startBlocker()?.let { return Results.message(a, it) }
        val pid = rt.profile().id
        draft.forEach { (ref, v) -> if (v != null) rt.workouts.library.setSpeed(pid, ref, v, range) }
        val settings = rt.workouts.library.settings(pid)
        // Гість не зберігає налаштувань — беремо підтверджені значення з екрана.
        val speeds = PersonalSpeeds(settings.speeds.tenths + draft.filterValues { it != null }.mapValues { range.clamp(it.value!!) })
        when (val r = WorkoutResolver.resolve(w, speeds, rt.profiles.limits(), choice, settings.hrZone)) {
            is Resolution.NeedsSpeeds -> Results.message(a, "Задайте швидкість: ${r.missing.joinToString { it.name }}")
            is Resolution.Ready -> Results.start(a, rt) { rt.startWorkout(tap, LibraryRun(r, planContext)) }
        }
    }

    // ------------------------------------------------------------------ Класичні програми

    private fun classicSummary(p: Program, limits: ProfileLimits): String {
        val speed = p.segments.maxOf { ProgramTargets.speed(it, limits) }
        val incline = p.segments.maxOf { ProgramTargets.incline(it, limits) }
        return "≈ ${p.estimatedSeconds / 60} хв · до ${Format.speed(speed)} км/год · до $incline %"
    }

    private fun buildClassic(p: Program) {
        val limits = rt.profiles.limits()
        right.addView(a.label(p.name, 34, Palette.TEXT, bold = true))
        right.addView(a.label("${p.description}\n${classicSummary(p, limits)} · сегментів: ${p.segments.size} · фіксовані швидкості", 24, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val clipped = (limits.maxSpeedTenthsKmh?.let { it < p.maxSpeedTenthsKmh } ?: false) || (limits.maxInclinePercent?.let { it < p.maxInclinePercent } ?: false)
        if (clipped) right.addView(a.label("обрізано лімітами профілю", 22, Palette.WARN))
        right.addView(ProgramChartView(a).apply { set(ProgramChart.bars(p, limits), -1, null) }, lp(MATCH, a.dp(220)).apply { topMargin = a.dp(12) })
        right.addView(a.label("Програма не зупиняє полотно: наприкінці заминка, далі — «Стоп» за вами.", 22, Palette.TEXT_3), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        right.addView(startNote, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val start = a.button("▶  Почати", 40, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 24) {}
        start.onHumanTap(filterObscured = true) { tap -> Results.start(a, rt) { rt.startProgram(tap, p) } }
        startButton = start
        val startRow = a.horizontal()
        startRow.fill()
        startRow.addView(GhostChooser.button(a, rt) { p.id }, lp(WRAP, a.dp(88)).apply { rightMargin = a.dp(16) })
        startRow.addView(start, lp(a.dp(320), a.dp(112)))
        right.addView(startRow, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
    }

    // ------------------------------------------------------------------ Плани

    private fun buildPlanList() {
        val pid = rt.profile().id
        val level = rt.workouts.library.settings(pid).level
        val suggested = Recommender.suggest(level).plans
        val started = rt.workouts.library.startedPlans(pid).map { it.planId }.toSet()
        rt.workouts.pendingSurvey?.let { s ->
            left.addView(a.button("Оцінити останнє заняття", 24, Palette.WARN, Palette.ON_WARN, radiusDp = 20) { showSurvey(s) }, lp(MATCH, a.dp(80)).apply { bottomMargin = a.dp(8) })
        }
        for (p in PlanCatalog.ALL) {
            val marks = listOfNotNull(if (p in suggested) "рекомендовано" else null, if (p.id in started) "розпочато" else null).joinToString(" · ")
            left.addView(item("План ${p.letter} — ${p.nameUk}", marks.ifEmpty { p.prerequisite.take(48) }, p == plan) { plan = p; rebuild() }, itemLp())
        }
        left.addView(a.label("План — послідовність занять, а не тижневий таймер. Наступне заняття лише пропонується; старт — завжди вашим дотиком.", 22, Palette.TEXT_3), lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
    }

    private fun buildPlan(p: Plan) {
        val pid = rt.profile().id
        val lib = rt.workouts.library
        val progress = lib.progress(pid, p)
        val track = p.track(progress.trackId)
        val log = lib.log(pid, p).filter { it.trackId == track.id }
        right.addView(a.label("План ${p.letter} — ${p.nameUk}", 34, Palette.TEXT, bold = true))
        right.addView(a.label(p.about, 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        right.addView(a.label("Передумова: ${p.prerequisite}", 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        if (p.tracks.size > 1) {
            val row = a.horizontal()
            for (t in p.tracks) {
                row.addView(
                    a.button(t.nameUk, 22, if (t.id == track.id) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 16) {
                        lib.choose(pid, p, t.id, 0, 0)
                        rebuild()
                    },
                    lp(WRAP, a.dp(64)).apply { rightMargin = a.dp(8) },
                )
            }
            val scroll = HorizontalScrollView(a)
            scroll.addView(row)
            right.addView(scroll, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        }

        // Вказівник з БД — у межах плану, навіть якщо план у новій версії коротший.
        val stageIndex = progress.stageIndex.coerceIn(0, track.stages.lastIndex)
        val stage = track.stages[stageIndex]
        val sessionIndex = progress.sessionIndex.coerceIn(0, stage.sessions.lastIndex)
        val nextId = stage.sessions[sessionIndex].workoutId
        val next = WorkoutCatalog.get(nextId)
        val box = a.vertical().apply {
            background = rounded(Palette.SURFACE_2, a.dp(16))
            setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(16))
        }
        box.addView(a.label("Наступне: етап ${stage.code}, заняття ${sessionIndex + 1} — ${next.nameUk} (${next.totalSeconds / 60} хв)", 26, Palette.TEXT, bold = true))
        box.addView(a.label(progress.reason.uk.replaceFirstChar { it.uppercase() }, 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        val alternatives = stage.sessions[sessionIndex].alternatives
        if (alternatives.isNotEmpty()) box.addView(a.label("Або: " + alternatives.joinToString { WorkoutCatalog.get(it).nameUk }, 22, Palette.TEXT_2))
        lib.afterBreak(pid, p)?.let { r ->
            box.addView(a.label("Давно не було занять — можна почати з етапу ${track.stages[r.stageIndex].code}: ${WorkoutCatalog.get(r.workoutId).nameUk}", 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        }
        val easier = PlanLogic.recommend(p, track.id, log).easierStage
        val actions = a.horizontal()
        actions.addView(
            a.button("Відкрити заняття", 24, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 20) {
                tab = Tab.CATALOG
                selectWorkout(next, PlanRef(p.id, track.id, stageIndex, sessionIndex))
            },
            lp(WRAP, a.dp(80)),
        )
        actions.space(a.dp(8))
        actions.addView(a.button("Пропустити", 24, Palette.SURFACE_3, radiusDp = 20) { lib.skip(pid, p); rebuild() }, lp(WRAP, a.dp(80)))
        if (easier != null) {
            actions.space(a.dp(8))
            actions.addView(a.button("Легший етап ${track.stages[easier].code}", 24, Palette.SURFACE_3, radiusDp = 20) { lib.choose(pid, p, track.id, easier, 0); rebuild() }, lp(WRAP, a.dp(80)))
        }
        box.addView(actions, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        right.addView(box, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })

        right.addView(a.label("Етапи (дотик по заняттю — повторити чи повернутися до нього)", 24, Palette.TEXT, bold = true), lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        track.stages.forEachIndexed { si, st ->
            val row = a.horizontal()
            val comfortable = PlanLogic.twoComfortable(log, si)
            val title = "${st.code}${if (st.optional) " (опц.)" else ""} · ${st.level().name}" + (if (comfortable) " ✓" else "")
            row.addView(a.label(title, 22, if (si == stageIndex) Palette.PRIMARY else Palette.TEXT_2, bold = si == stageIndex), lp(a.dp(170), WRAP))
            st.sessions.forEachIndexed { ci, session ->
                val w = WorkoutCatalog.get(session.workoutId)
                val done = log.count { it.stageIndex == si && it.sessionIndex == ci && PlanLogic.comfortable(it) }
                val current = si == stageIndex && ci == sessionIndex
                val label = "${w.nameUk}${if (session.easy) " (легке)" else ""}${if (done > 0) " ✓$done" else ""}"
                row.addView(
                    a.button(label, 20, if (current) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 12) {
                        lib.choose(pid, p, track.id, si, ci)
                        rebuild()
                    },
                    lp(0, a.dp(72), 1f).apply { leftMargin = a.dp(6) },
                )
            }
            right.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(6) })
        }
        right.addView(
            a.button("Почати план з нуля", 22, Palette.DANGER_BG, Palette.DANGER, radiusDp = 16) {
                AlertDialog.Builder(a)
                    .setMessage("Скинути прогрес плану ${p.letter}? Записи в історії тренувань лишаться.")
                    .setPositiveButton("Скинути") { _, _ ->
                        lib.reset(pid, p)
                        rebuild()
                    }
                    .setNegativeButton("Залишити", null)
                    .show()
            },
            lp(WRAP, a.dp(64)).apply { topMargin = a.dp(16) },
        )
    }

    // ------------------------------------------------------------------ Мої швидкості

    private fun buildSpeeds() {
        val pid = rt.profile().id
        val lib = rt.workouts.library
        val settings = lib.settings(pid)
        val range = SpeedRange.of(rt.profiles.limits())
        left.addView(a.label("Рівень досвіду", 28, Palette.TEXT, bold = true))
        left.addView(a.label("Рекомендований досвід, а не медичний допуск. Невідомий — пропонуємо як L0.", 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(4) })
        val levelChoices: List<Level?> = listOf(null) + Level.entries
        for (l in levelChoices) {
            left.addView(
                item(l?.name ?: "Не знаю", l?.uk ?: "рекомендації як для L0", settings.level == l) {
                    lib.setLevel(pid, l)
                    rebuild()
                },
                lp(MATCH, a.dp(88)).apply { topMargin = a.dp(8) },
            )
        }
        if (rt.profile().isGuest) left.addView(a.label("Гість: налаштування не зберігаються.", 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })

        right.addView(a.label("Мої швидкості", 34, Palette.TEXT, bold = true))
        right.addView(
            a.label("Швидкість під відчуття, а не норма. Приклади E/W/B — лише для першого налаштування. Межі: ${Format.speed(range.minTenths)}–${Format.speed(range.maxTenths)} км/год (доріжка й ліміт профілю). Тесту максимальної швидкості чи пульсу немає.", 22, Palette.TEXT_2),
            lp(MATCH, WRAP).apply { topMargin = a.dp(4) },
        )
        for (ref in SpeedRef.entries) {
            val row = a.horizontal()
            row.addView(a.label("${ref.name} — ${ref.uk}\nRPE ${ref.rpe}, ${ref.talk}", 22, Palette.TEXT_2), lp(0, WRAP, 1f))
            val saved = settings.speeds[ref]
            if (ref.basic) {
                val value = saved ?: ref.exampleTenths!!
                row.addView(a.button("−", 32, Palette.SURFACE_3) { lib.setSpeed(pid, ref, value - SPEED_STEP, range); rebuild() }, lp(a.dp(80), a.dp(72)))
                row.addView(
                    a.label(Format.speed(value) + if (saved == null) " (приклад)" else "", 28, if (saved == null) Palette.TEXT_3 else Palette.SPEED, bold = true).apply { gravity = Gravity.CENTER },
                    lp(a.dp(260), WRAP),
                )
                row.addView(a.button("+", 32, Palette.SURFACE_3) { lib.setSpeed(pid, ref, value + SPEED_STEP, range); rebuild() }, lp(a.dp(80), a.dp(72)))
            } else {
                row.addView(
                    a.label(saved?.let { Format.speed(it) + " км/год" } ?: "задається при виборі тренування", 24, if (saved == null) Palette.TEXT_3 else Palette.SPEED).apply { gravity = Gravity.CENTER },
                    lp(a.dp(420), WRAP),
                )
            }
            right.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        }
        right.addView(a.label("Під час заняття швидкість і нахил можна знизити в будь-який момент. Перед кожним запуском збережені значення показуються для підтвердження.", 22, Palette.TEXT_3), lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
    }

    // ------------------------------------------------------------------ Опитування

    /** Після заняття бібліотеки: «Легко» / «Посильно» / «Занадто важко» / «Зупинився через погане самопочуття». */
    private fun showSurvey(s: PendingSurvey) {
        if (a.isFinishing || a.isDestroyed || shownSurvey == s) return
        shownSurvey = s
        val name = WorkoutCatalog.byId(s.record.workoutId)?.nameUk ?: s.record.workoutId
        val options = Feedback.entries
        AlertDialog.Builder(a)
            .setTitle("Як пройшло «$name»?")
            .setItems(options.map { it.uk }.toTypedArray()) { _, which ->
                val f = options[which]
                val hint = rt.workouts.answer(s, f)
                if (f == Feedback.UNWELL || f == Feedback.TOO_HARD) {
                    AlertDialog.Builder(a).setMessage(SAFETY).setPositiveButton("Зрозуміло", null).show()
                } else if (hint != null) {
                    Results.message(a, "План: $hint")
                }
                rebuild()
            }
            .setNegativeButton("Пізніше") { _, _ -> shownSurvey = null }
            .setOnCancelListener { shownSurvey = null }
            .show()
    }

    private companion object {
        val CLASSIC = Any()
        const val SPEED_STEP = 1

        /** Орієнтовні значення лише для форми графіка, коли J/M/H/T ще не задані. */
        val PREVIEW_TENTHS = mapOf(
            SpeedRef.E to 25, SpeedRef.W to 35, SpeedRef.B to 45, SpeedRef.J to 70, SpeedRef.M to 85, SpeedRef.H to 100, SpeedRef.T to 95,
        )

        const val EASING = "Будь-коли знизьте швидкість чи нахил (−/+ знизу або клавіатурою) — програма стане на паузу, " +
            "а «Продовжити полегшено» збереже зниження до кінця. Перед кожним підвищенням — попередження за 10 с: " +
            "«Відмовитися» чи «Зменшити». Переходи плавні. «Легка заминка» — завершити раніше. Полотно програма не зупиняє: «Стоп» — за вами."

        /** Повідомлення безпеки (розділ 7.6 специфікації). */
        const val SAFETY = "Безпека: якщо біль чи тиск у грудях, запаморочення, переднепритомний стан, незвично сильна задишка " +
            "або інші тривожні симптоми — припиніть заняття. За тяжких або стійких симптомів зверніться по невідкладну допомогу. " +
            "Якщо стан здоров'я викликає занепокоєння — порадьтеся з лікарем до початку занять. Аварійна зупинка й ключ безпеки " +
            "працюють незалежно від програми."
    }
}
