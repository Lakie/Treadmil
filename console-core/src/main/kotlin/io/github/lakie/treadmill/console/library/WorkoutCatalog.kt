package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.library.SpeedRef.B
import io.github.lakie.treadmill.console.library.SpeedRef.E
import io.github.lakie.treadmill.console.library.SpeedRef.H
import io.github.lakie.treadmill.console.library.SpeedRef.J
import io.github.lakie.treadmill.console.library.SpeedRef.M
import io.github.lakie.treadmill.console.library.SpeedRef.T
import io.github.lakie.treadmill.console.library.SpeedRef.W
import java.util.Locale

/**
 * Будівник сегментів для каталогу: `work(B, 60)`, `rec(W, 120)`, `fix(1800, 4.828032, 12)`,
 * `times(4) { … }`. Нахил без аргументу — 0 %, не попереднє значення (розділ 4).
 */
internal class SegmentsBuilder {
    val steps = ArrayList<WorkoutStep>()

    fun work(ref: SpeedRef, seconds: Int, incline: Int = 0) = add(SegmentKind.WORK, SpeedTarget.Ref(ref), seconds, incline)

    fun rec(ref: SpeedRef, seconds: Int, incline: Int = 0) = add(SegmentKind.RECOVERY, SpeedTarget.Ref(ref), seconds, incline)

    fun fix(seconds: Int, kmh: Double, incline: Int) = add(SegmentKind.WORK, SpeedTarget.Fixed(kmh), seconds, incline)

    fun times(n: Int, block: SegmentsBuilder.() -> Unit) {
        steps += WorkoutStep.Repeat(n, SegmentsBuilder().apply(block).steps)
    }

    private fun add(kind: SegmentKind, speed: SpeedTarget, seconds: Int, incline: Int) {
        steps += WorkoutStep.One(WorkoutSegment(kind, seconds, speed, incline))
    }
}

/**
 * Каталог бібліотеки тренувань — **Kotlin DSL** (`docs/programs/workout-library.md`, «Чому DSL»):
 * компілятор перевіряє ID швидкостей, типи й категорії; не потрібен JSON-парсер у `:console-core`
 * (у ньому немає залежностей); тест звіряє кожну тривалість із таблицею специфікації.
 *
 * Специфікація: `docs/programs/workout-library-spec.md`; розбіжності й рішення —
 * `docs/programs/workout-library-notes.md`.
 */
public object WorkoutCatalog {
    /** WU/CD за замовчуванням (розділ 4). */
    public const val DEFAULT_WARMUP_SEC: Int = 300
    public const val DEFAULT_COOLDOWN_SEC: Int = 300

    /** Довша розминка для HIIT 30/60, 4×4 і Плану E. */
    public const val LONG_WARMUP_SEC: Int = 600

    private val walk = setOf(Mode.WALK)
    private val run = setOf(Mode.RUN)
    private val both = setOf(Mode.WALK, Mode.RUN)

    private fun w(
        id: String,
        uk: String,
        en: String,
        category: Category,
        level: Level,
        total: String,
        maxLevel: Level = level,
        origin: Origin = Origin.PRODUCT_TEMPLATE,
        modes: Set<Mode> = walk,
        warmup: Int = DEFAULT_WARMUP_SEC,
        cooldown: Int = DEFAULT_COOLDOWN_SEC,
        goal: String = "",
        note: String = "",
        workChoice: List<SpeedRef> = emptyList(),
        planOnly: Boolean = false,
        extra: Set<Category> = emptySet(),
        body: SegmentsBuilder.() -> Unit,
    ): Workout {
        val core = SegmentsBuilder().apply(body).steps
        val steps = buildList {
            add(WorkoutStep.One(WorkoutSegment(SegmentKind.WARMUP, warmup, SpeedTarget.Ref(E), 0)))
            addAll(core)
            add(WorkoutStep.One(WorkoutSegment(SegmentKind.COOLDOWN, cooldown, SpeedTarget.Ref(E), 0)))
        }
        return Workout(
            id = id, version = 1, nameUk = uk, nameEn = en, category = category, level = level, maxLevel = maxLevel,
            origin = origin, modes = modes, steps = steps, declaredSeconds = parseTotal(total), goal = goal, note = note,
            workChoice = workChoice, planOnly = planOnly, extraCategories = extra,
        )
    }

    /** «28:30» → 1710 с; «20 хв» → 1200 с. */
    internal fun parseTotal(text: String): Int {
        val t = text.removeSuffix(" хв")
        val parts = t.split(':')
        return parts[0].toInt() * 60 + (parts.getOrNull(1)?.toInt() ?: 0)
    }

    private const val EARLY_OK = "Можна завершити раніше, якщо втомились або некомфортно."
    private const val INCLINE_NOTE = "W на схилі може відчуватися значно важчим — тоді зменште швидкість або нахил. " +
        "Якщо доводиться постійно триматися за поручні, знизьте навантаження."

    // ---------------------------------------------------------------- 5.1 Getting Started / Recovery

    private val gettingStarted = listOf(
        w("start_12", "Перші кроки", "First Steps", Category.GETTING_STARTED, Level.L0, "12:00", goal = "Звикання до полотна", note = EARLY_OK) { work(E, 120) },
        w("start_15", "Легкий старт", "Easy Start", Category.GETTING_STARTED, Level.L0, "15:00", goal = "Комфортна ходьба", note = EARLY_OK) { work(W, 300) },
        w("start_20", "Легка ходьба", "Easy Walk", Category.GETTING_STARTED, Level.L0, "20:00", goal = "Збільшення часу ходьби", note = EARLY_OK) { work(W, 600) },
        w("walk_25", "Комфортна ходьба", "Comfortable Walk", Category.GETTING_STARTED, Level.L1, "25:00", goal = "Ходьба без зупинок") { work(W, 900) },
        w("walk_30", "Базова ходьба", "Foundation Walk", Category.GETTING_STARTED, Level.L1, "30:00", goal = "Стабільна база") { work(W, 1200) },
        w("recovery_20", "Відновлювальна ходьба", "Recovery Walk", Category.RECOVERY, Level.L0, "20:00", goal = "Дуже легка активність", note = EARLY_OK) { work(E, 600) },
    )

    // ---------------------------------------------------------------- 5.2 Walking

    private const val IWT_NOTE = "Японська інтервальна ходьба (Nemoto et al., 2007): п'ять пар по 3 хв — спокійно й енергійно. " +
        "B за відчуттям — домашня адаптація, а не точне відтворення інтенсивності дослідження."

    private val walking = listOf(
        w("walk_intervals_1", "Інтервальна ходьба 1", "Walk Intervals 1", Category.WALKING, Level.L1, "22:00") { times(4) { work(B, 60); rec(W, 120) } },
        w("walk_intervals_2", "Інтервальна ходьба 2", "Walk Intervals 2", Category.WALKING, Level.L2, "26:00") { times(4) { work(B, 120); rec(W, 120) } },
        w("walk_progressive", "Прогресивна ходьба", "Progressive Walk", Category.WALKING, Level.L2, "30:00") {
            work(W, 300); work(B, 300); rec(W, 120); work(B, 480)
        },
        w("brisk_walk_30", "Енергійна ходьба", "Brisk Walk", Category.WALKING, Level.L2, "30:00") { work(B, 1200) },
        w(
            "iwt_adapted", "Японська інтервальна ходьба (адаптація)", "3+3 Interval Walking", Category.WALKING, Level.L2, "40:00",
            origin = Origin.ADAPTED, note = IWT_NOTE, extra = setOf(Category.PROTOCOLS),
        ) { times(5) { rec(W, 180); work(B, 180) } },
    )

    // ---------------------------------------------------------------- 5.3 Incline

    /** 3 mph у км/год, точно (1 mi = 1,609344 км). */
    public const val THREE_MPH_KMH: Double = 4.828032

    private const val P12330_NOTE = "12-3-30: 12 % нахилу, 3 mph ≈ 4,83 км/год, 30 хв робочої частини (не 3 км/год і не 12°). " +
        "Не для першого запуску новачка. Зміна швидкості, часу чи нахилу — варіант «адаптовано»."

    private val incline = listOf(
        w("incline_intro", "Перший нахил", "Incline Intro", Category.INCLINE, Level.L1, "20:00", note = INCLINE_NOTE) { times(2) { work(W, 120, 1); rec(W, 180, 0) } },
        w("incline_3", "Легкий підйом", "Gentle Incline", Category.INCLINE, Level.L2, "30:00", note = INCLINE_NOTE) { work(W, 1200, 3) },
        w("incline_5", "Базовий підйом", "Base Incline", Category.INCLINE, Level.L2, "30:00", note = INCLINE_NOTE) { work(W, 1200, 5) },
        w("incline_8", "Підйом 8%", "Incline Challenge", Category.INCLINE, Level.L3, "30:00", note = INCLINE_NOTE) { work(W, 1200, 8) },
        w("hill_climb", "Сходження", "Hill Climb", Category.INCLINE, Level.L2, "30:00", note = INCLINE_NOTE) {
            for (i in 1..5) work(W, 240, i)
        },
        w("rolling_hills", "Пагорби", "Rolling Hills", Category.INCLINE, Level.L2, "30:00", note = INCLINE_NOTE) {
            times(4) { rec(W, 120, 1); work(W, 120, 4); rec(W, 60, 2) }
        },
        w("hill_pyramid", "Піраміда нахилу", "Hill Pyramid", Category.INCLINE, Level.L2, "25:00", note = INCLINE_NOTE) {
            for (i in listOf(1, 3, 5, 3, 1)) work(W, 180, i)
        },
        w(
            "protocol_12330", "Ходьба 12-3-30", "12-3-30", Category.INCLINE, Level.L4, "40:00",
            origin = Origin.PROTOCOL, note = P12330_NOTE, extra = setOf(Category.PROTOCOLS),
        ) { fix(1800, THREE_MPH_KMH, 12) },
    )

    // ---------------------------------------------------------------- 5.4 Run & Walk / Endurance

    private const val AEROBIC_NOTE = "Комфортне стійке зусилля, RPE 3–5. Свою зону пульсу можна показати як підказку — " +
        "це не вимірювання фізіологічної «Zone 2» і не гарантія потрапляння в неї."

    private val runWalk = listOf(
        w("run_intro_1", "Перші пробіжки", "First Jog", Category.RUN_WALK, Level.L2, "25:00", modes = both) { times(5) { work(J, 30); rec(W, 150) } },
        w("run_intro_2", "Біг із ходьбою", "Run & Walk", Category.RUN_WALK, Level.L2, "28:00", modes = both) { times(6) { work(J, 60); rec(W, 120) } },
        w("steady_run", "Легкий рівномірний біг", "Easy Run", Category.ENDURANCE, Level.L3, "30:00", modes = run) { work(J, 1200) },
        w("endurance_run", "Біг на витривалість", "Endurance Run", Category.ENDURANCE, Level.L3, "40:00", modes = run) { work(J, 1800) },
        w(
            "aerobic_base", "Аеробна база (Zone 2-style)", "Aerobic Base", Category.ENDURANCE, Level.L2, "40:00",
            maxLevel = Level.L3, modes = both, note = AEROBIC_NOTE, workChoice = listOf(W, J),
        ) { work(W, 1800) },
    )

    // ---------------------------------------------------------------- 5.5 Intervals

    private const val HIIT_NOTE = "Не спринт на максимум; можна виконувати інтенсивною ходьбою. Якщо доріжка не встигає " +
        "розігнатися в межах відрізка — оберіть довший, менш інтенсивний шаблон (hiit_prep_1, hiit_prep_2)."
    private const val NOR_NOTE = "Норвезькі 4×4 (NTNU): 10 хв розминки, 4 відрізки по 4 хв, між ними 3 × 3 хв легше, 5 хв заминки. " +
        "H — ручне індивідуальне зусилля; пульс лише орієнтир, не команда різко прискоритися."

    private val intervals = listOf(
        w("tempo_intro", "Вступ до темпового бігу", "Tempo Intro", Category.INTERVALS, Level.L3, "25:00", modes = run) { times(3) { work(M, 180); rec(J, 120) } },
        w("tempo_run", "Темповий біг", "Tempo Run", Category.INTERVALS, Level.L4, "30:00", modes = run) { work(J, 300); work(T, 900) },
        w(
            "hiit_30_60", "Інтервали 30/60", "HIIT 30/60", Category.INTERVALS, Level.L4, "24:00",
            modes = both, warmup = LONG_WARMUP_SEC, note = HIIT_NOTE,
        ) { times(6) { work(H, 30); rec(E, 60) } },
        w(
            "norwegian_4x4", "Норвезькі інтервали", "Norwegian 4×4", Category.INTERVALS, Level.L4, "40:00",
            origin = Origin.ADAPTED, modes = both, warmup = LONG_WARMUP_SEC, note = NOR_NOTE, extra = setOf(Category.PROTOCOLS),
        ) { times(3) { work(H, 240); rec(W, 180) }; work(H, 240) },
    )

    /** 28 базових тренувань розділу 5 — у порядку таблиць. */
    public val BASE: List<Workout> = gettingStarted + walking + incline + runWalk + intervals

    // ---------------------------------------------------------------- Додаткові ID планів (розділ 6)

    private val planB = listOf(
        w("iwt_short", "Інтервальна ходьба 3+3, коротка", "IWT Short", Category.WALKING, Level.L2, "28:00", planOnly = true) { times(3) { rec(W, 180); work(B, 180) } },
        w("iwt_mid", "Інтервальна ходьба 3+3, середня", "IWT Mid", Category.WALKING, Level.L2, "34:00", planOnly = true) { times(4) { rec(W, 180); work(B, 180) } },
    )

    private fun inclinePlan(id: String, workSec: Int, incline: Int, level: Level, total: String) =
        w(id, "Нахил $incline %, ${workSec / 60} хв", "Incline $incline%, ${workSec / 60} min", Category.INCLINE, level, total, note = INCLINE_NOTE, planOnly = true) {
            work(W, workSec, incline)
        }

    private val planC = listOf(
        inclinePlan("incline_1_10_plan", 600, 1, Level.L1, "20 хв"),
        inclinePlan("incline_1_20_plan", 1200, 1, Level.L1, "30 хв"),
        inclinePlan("incline_2_plan", 1200, 2, Level.L2, "30 хв"),
        inclinePlan("incline_4_plan", 1200, 4, Level.L2, "30 хв"),
        inclinePlan("incline_6_plan", 1200, 6, Level.L3, "30 хв"),
        inclinePlan("incline_7_plan", 1200, 7, Level.L3, "30 хв"),
        inclinePlan("incline_9_plan", 1200, 9, Level.L4, "30 хв"),
        inclinePlan("incline_10_plan", 1200, 10, Level.L4, "30 хв"),
        inclinePlan("incline_11_plan", 1200, 11, Level.L4, "30 хв"),
        inclinePlan("incline_12_plan", 1200, 12, Level.L4, "30 хв"),
        inclinePlan("incline_12_25_plan", 1500, 12, Level.L4, "35 хв"),
        inclinePlan("incline_12_30_plan", 1800, 12, Level.L4, "40 хв"),
    )

    /** Couch to 5K (NHS), домашня адаптація: 0 %, J/W особисті, WU/CD по 300 с. */
    private fun c25k(week: Int, session: Int, total: String, body: SegmentsBuilder.() -> Unit) = w(
        id = String.format(Locale.ROOT, "c25k_w%02d_s%02d", week, session),
        uk = "Couch to 5K: тиждень $week, заняття $session",
        en = "Couch to 5K: week $week, run $session",
        category = Category.RUN_WALK,
        level = if (week <= 4) Level.L2 else Level.L3,
        total = total,
        origin = Origin.ADAPTED,
        modes = both,
        planOnly = true,
        body = body,
    )

    private val planD: List<Workout> = buildList {
        for (s in 1..3) add(c25k(1, s, "28:30") { times(7) { work(J, 60); rec(W, 90) }; work(J, 60) })
        for (s in 1..3) add(c25k(2, s, "29:00") { times(5) { work(J, 90); rec(W, 120) }; work(J, 90) })
        for (s in 1..3) {
            add(c25k(3, s, "25:00") { work(J, 90); rec(W, 90); work(J, 180); rec(W, 180); work(J, 90); rec(W, 90); work(J, 180) })
        }
        for (s in 1..3) {
            add(c25k(4, s, "31:30") { work(J, 180); rec(W, 90); work(J, 300); rec(W, 150); work(J, 180); rec(W, 90); work(J, 300) })
        }
        add(c25k(5, 1, "31:00") { work(J, 300); rec(W, 180); work(J, 300); rec(W, 180); work(J, 300) })
        add(c25k(5, 2, "31:00") { work(J, 480); rec(W, 300); work(J, 480) })
        add(c25k(5, 3, "30:00") { work(J, 1200) })
        add(c25k(6, 1, "34:00") { work(J, 300); rec(W, 180); work(J, 480); rec(W, 180); work(J, 300) })
        add(c25k(6, 2, "33:00") { work(J, 600); rec(W, 180); work(J, 600) })
        add(c25k(6, 3, "35:00") { work(J, 1500) })
        for (s in 1..3) add(c25k(7, s, "35:00") { work(J, 1500) })
        for (s in 1..3) add(c25k(8, s, "38:00") { work(J, 1680) })
        for (s in 1..3) add(c25k(9, s, "40:00") { work(J, 1800) })
    }

    /** План E: WU(600), CD(300) у всіх рядках; `_walk` — те саме з B замість M. */
    private fun prep(id: String, uk: String, en: String, total: String, walking: Boolean, body: SegmentsBuilder.(SpeedRef) -> Unit) = w(
        id = if (walking) "${id}_walk" else id,
        uk = if (walking) "$uk (ходьба)" else uk,
        en = if (walking) "$en (walking)" else en,
        category = Category.INTERVALS,
        level = if (walking) Level.L2 else Level.L3,
        total = total,
        modes = if (walking) walk else run,
        warmup = LONG_WARMUP_SEC,
        planOnly = true,
    ) { body(if (walking) B else M) }

    private val planE: List<Workout> = buildList {
        for (walking in listOf(false, true)) {
            add(prep("intervals_prep_1", "Підготовка до інтервалів 1", "Intervals Prep 1", "27 хв", walking) { x -> times(4) { work(x, 60); rec(W, 120) } })
            add(prep("intervals_prep_2", "Підготовка до інтервалів 2", "Intervals Prep 2", "31 хв", walking) { x -> times(4) { work(x, 120); rec(W, 120) } })
            add(prep("intervals_prep_3", "Підготовка до інтервалів 3", "Intervals Prep 3", "33 хв", walking) { x -> times(3) { work(x, 180); rec(W, 180) } })
            add(prep("intervals_prep_4", "Підготовка до інтервалів 4 (3×4)", "Intervals Prep 4 (3×4)", "33 хв", walking) { x -> times(2) { work(x, 240); rec(W, 180) }; work(x, 240) })
            add(prep("intervals_prep_5", "Підготовка до інтервалів 5 (4×4)", "Intervals Prep 5 (4×4)", "40 хв", walking) { x -> times(3) { work(x, 240); rec(W, 180) }; work(x, 240) })
        }
        add(prep("hiit_prep_1", "Підготовка до HIIT 1", "HIIT Prep 1", "23 хв", false) { x -> times(4) { work(x, 30); rec(W, 90) } })
        add(prep("hiit_prep_2", "Підготовка до HIIT 2", "HIIT Prep 2", "24 хв", false) { x -> times(6) { work(x, 30); rec(W, 60) } })
    }

    /** Додаткові ID планів — не входять у 28 базових, але запускаються з плану й каталогу. */
    public val PLAN_ONLY: List<Workout> = planB + planC + planD + planE

    public val ALL: List<Workout> = BASE + PLAN_ONLY

    private val byId: Map<String, Workout> = ALL.associateBy { it.id }

    init {
        require(byId.size == ALL.size) { "повторений id у каталозі" }
    }

    public fun byId(id: String): Workout? = byId[id]

    public fun get(id: String): Workout = byId[id] ?: throw IllegalArgumentException("немає тренування «$id»")

    /** Тренування категорії, не вище [maxLevel] (за нижньою межею рівня); додаткові ID — у кінці. */
    public fun browse(category: Category?, maxLevel: Level?): List<Workout> = ALL.filter { w ->
        (category == null || w.inCategory(category)) && (maxLevel == null || w.level <= maxLevel)
    }.sortedBy { if (it.planOnly) 1 else 0 }
}
