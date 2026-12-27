package io.github.lakie.treadmill.console.library

/**
 * Заняття етапу плану. [alternatives] — рівноцінні заміни (легке заняття Плану C: `walk_30`
 * або `recovery_20`). [easy] — легке заняття між рівневими: не рахується в правило «два
 * останні комфортні заняття на рівні».
 */
public data class PlanSession(val workoutId: String, val alternatives: List<String> = emptyList(), val easy: Boolean = false) {
    val options: List<String> get() = listOf(workoutId) + alternatives
}

/** Етап плану (може відображатися як тиждень, але його дозволено повторювати скільки завгодно). */
public data class PlanStage(
    val code: String,
    val sessions: List<PlanSession>,
    val goal: String = "",
    /** Опційний етап (C2a, C13, E6): у рекомендаціях не пропонується сам, лише вибором людини. */
    val optional: Boolean = false,
) {
    init {
        require(sessions.isNotEmpty()) { "етап $code без занять" }
    }

    /** Рівень етапу — найвищий серед рівневих занять. */
    public fun level(): Level = sessions.filter { !it.easy }.ifEmpty { sessions }.maxOf { WorkoutCatalog.get(it.workoutId).level }
}

/** Гілка плану: основна, ходьба замість бігу, HIIT Prep тощо. */
public data class PlanTrack(val id: String, val nameUk: String, val stages: List<PlanStage>) {
    init {
        require(stages.isNotEmpty()) { "гілка $id без етапів" }
    }
}

/** План — послідовність занять, а не тижневий таймер (розділ 6.1). */
public data class Plan(
    val id: String,
    val version: Int,
    val letter: String,
    val nameUk: String,
    val nameEn: String,
    val about: String,
    val prerequisite: String,
    val tracks: List<PlanTrack>,
) {
    public fun track(id: String?): PlanTrack = tracks.firstOrNull { it.id == id } ?: tracks.first()

    /** Усі ID тренувань плану (з альтернативами). */
    val workoutIds: Set<String> get() = tracks.flatMapTo(LinkedHashSet()) { t -> t.stages.flatMap { s -> s.sessions.flatMap { it.options } } }
}

/** Каталог планів A–E (розділ 6). */
public object PlanCatalog {
    public const val MAIN: String = "main"

    private fun s(vararg ids: String) = ids.map { PlanSession(it) }

    private fun stage(code: String, vararg ids: String, goal: String = "", optional: Boolean = false) = PlanStage(code, s(*ids), goal, optional)

    public val A: Plan = Plan(
        id = "plan_a", version = 1, letter = "A", nameUk = "Перші кроки", nameEn = "First Steps",
        about = "Для тих, хто не займається регулярно або повертається до активності. Орієнтовно 4 тижні або більше.",
        prerequisite = "Без вимог. Якщо навіть A1 важко — коротша легка ходьба (recovery_20, start_12) з можливістю завершити раніше.",
        tracks = listOf(
            PlanTrack(
                MAIN, "Основна",
                listOf(
                    stage("A1", "start_12", "start_12", "start_15", goal = "Звикнути до доріжки"),
                    stage("A2", "start_15", "start_20", "start_20", goal = "Збільшити час"),
                    stage("A3", "start_20", "walk_25", "walk_25", goal = "Комфортно ходити"),
                    stage("A4", "walk_25", "walk_30", "walk_30", goal = "Базова рівна ходьба"),
                ),
            ),
        ),
    )

    public val B: Plan = Plan(
        id = "plan_b", version = 1, letter = "B", nameUk = "Від ходьби до IWT", nameEn = "Walking to IWT",
        about = "Від звичайної ходьби до японської інтервальної ходьби 3+3. B — енергійна, а не максимально швидка ходьба.",
        prerequisite = "Комфортна базова ходьба (План A або еквівалент).",
        tracks = listOf(
            PlanTrack(
                MAIN, "Основна",
                listOf(
                    stage("B1", "walk_30", "walk_intervals_1", "walk_intervals_1"),
                    stage("B2", "walk_intervals_1", "walk_intervals_2", "walk_intervals_2"),
                    stage("B3", "walk_intervals_2", "iwt_short", "iwt_short"),
                    stage("B4", "iwt_mid", "iwt_mid", "iwt_mid"),
                    PlanStage("B5", listOf(PlanSession("iwt_adapted"), PlanSession("walk_30", easy = true), PlanSession("iwt_adapted"))),
                ),
            ),
        ),
    )

    /** Етап Плану C: два заняття рівня і одне легке (`walk_30` або `recovery_20`) між ними. */
    private fun c(code: String, id: String, goal: String, optional: Boolean = false) = PlanStage(
        code,
        listOf(PlanSession(id), PlanSession("walk_30", listOf("recovery_20"), easy = true), PlanSession(id)),
        goal,
        optional,
    )

    public val C: Plan = Plan(
        id = "plan_c", version = 1, letter = "C", nameUk = "Шлях до 12-3-30", nameEn = "Road to 12-3-30",
        about = "За бажанням наблизитися до 12-3-30. Швидкість W — особиста й не підвищується разом із нахилом чи часом. " +
            "Зупинка на комфортному нахилі — нормальний результат.",
        prerequisite = "Комфортна ходьба 30 хв.",
        tracks = listOf(
            PlanTrack(
                MAIN, "Основна",
                listOf(
                    c("C1", "incline_intro", "Звикання до нахилу"),
                    c("C1a", "incline_1_10_plan", "Проміжний рівень 1 %, 10 хв"),
                    c("C1b", "incline_1_20_plan", "Проміжний рівень 1 %, 20 хв"),
                    c("C1c", "incline_2_plan", "Проміжний рівень 2 %"),
                    c("C2", "incline_3", "Невеликий нахил"),
                    c("C2a", "incline_4_plan", "Проміжний рівень 4 % (за потреби)", optional = true),
                    c("C3", "incline_5", "Нахил 5 %"),
                    c("C4", "incline_6_plan", "Нахил 6 %"),
                    c("C5", "incline_7_plan", "Нахил 7 %"),
                    c("C6", "incline_8", "Нахил 8 %"),
                    c("C7", "incline_9_plan", "Нахил 9 %"),
                    c("C8", "incline_10_plan", "Нахил 10 %"),
                    c("C9", "incline_11_plan", "Нахил 11 %"),
                    c("C10", "incline_12_plan", "Нахил 12 %"),
                    c("C11", "incline_12_25_plan", "Час 25 хв"),
                    c("C12", "incline_12_30_plan", "Час 30 хв"),
                    c("C13", "protocol_12330", "Лише якщо комфортна швидкість 3 mph", optional = true),
                ),
            ),
        ),
    )

    public val D: Plan = Plan(
        id = "plan_d", version = 1, letter = "D", nameUk = "Від ходьби до бігу + Couch to 5K", nameEn = "Walk to Run + Couch to 5K",
        about = "Спершу 2–3 рази run_intro_1, потім 2–3 рази run_intro_2, далі Couch to 5K (NHS) — 9 етапів, 27 занять. " +
            "Ціль — 30 хв безперервного бігу; темп не прив'язаний до 5 км.",
        prerequisite = "Комфортна ходьба ≈ 30 хв; біг не викликає болю.",
        tracks = listOf(
            PlanTrack(
                MAIN, "Основна",
                buildList {
                    add(stage("D1", "run_intro_1", "run_intro_1", "run_intro_1", goal = "Перші пробіжки"))
                    add(stage("D2", "run_intro_2", "run_intro_2", "run_intro_2", goal = "Біг із ходьбою"))
                    for (week in 1..9) {
                        add(PlanStage("W$week", (1..3).map { PlanSession(String.format(java.util.Locale.ROOT, "c25k_w%02d_s%02d", week, it)) }, "Couch to 5K, тиждень $week"))
                    }
                },
            ),
        ),
    )

    /** Етап Плану E: одне інтервальне заняття і два легкі; етап повторюється щонайменше двічі. */
    private fun e(code: String, id: String, easy: List<String>, goal: String = "", optional: Boolean = false) = PlanStage(
        code,
        listOf(PlanSession(id), PlanSession(easy.first(), easy.drop(1), easy = true), PlanSession(easy.first(), easy.drop(1), easy = true)),
        goal,
        optional,
    )

    private val easyRun = listOf("steady_run", "walk_30", "recovery_20")
    private val easyWalk = listOf("walk_30", "recovery_20")

    public val E: Plan = Plan(
        id = "plan_e", version = 1, letter = "E", nameUk = "Вхід в інтервальні тренування", nameEn = "Intro to Intervals",
        about = "Не для абсолютних новачків. Одне інтервальне заняття на етап, два легкі, у різні дні; кожен етап — " +
            "щонайменше двічі перед переходом. Жодних максимальних спринтів. E6 і HIIT 30/60 — лише окреме свідоме рішення.",
        prerequisite = "Біг: легко бігти 20–30 хв. Ходьба: стабільна IWT і базова ходьба. За невідомої переносимості " +
            "навантажень — індивідуальна рекомендація лікаря.",
        tracks = listOf(
            PlanTrack(
                MAIN, "Біг (M)",
                listOf(
                    e("E1", "intervals_prep_1", easyRun),
                    e("E2", "intervals_prep_2", easyRun),
                    e("E3", "intervals_prep_3", easyRun),
                    e("E4", "intervals_prep_4", easyRun, "3×4 помірно"),
                    e("E5", "intervals_prep_5", easyRun, "4×4 помірно"),
                    e("E6", "norwegian_4x4", easyRun, "Висока інтенсивність", optional = true),
                ),
            ),
            PlanTrack(
                "walk", "Ходьба (B)",
                listOf(
                    e("E1", "intervals_prep_1_walk", easyWalk),
                    e("E2", "intervals_prep_2_walk", easyWalk),
                    e("E3", "intervals_prep_3_walk", easyWalk),
                    e("E4", "intervals_prep_4_walk", easyWalk, "3×4 енергійно"),
                    e("E5", "intervals_prep_5_walk", easyWalk, "4×4 енергійно"),
                    e("E6", "norwegian_4x4", easyWalk, "H — у межах безпечної ходи", optional = true),
                ),
            ),
            PlanTrack(
                "hiit", "HIIT Prep (після E3)",
                listOf(
                    e("E1", "intervals_prep_1", easyRun),
                    e("E2", "intervals_prep_2", easyRun),
                    e("E3", "intervals_prep_3", easyRun),
                    e("HP1", "hiit_prep_1", easyRun),
                    e("HP2", "hiit_prep_2", easyRun),
                    e("HP3", "hiit_30_60", easyRun, "Опційно, швидкість не росте сама", optional = true),
                ),
            ),
            PlanTrack(
                "tempo", "Темповий біг",
                listOf(
                    e("T1", "tempo_intro", easyRun, "Після сталого легкого бігу"),
                    e("T2", "tempo_run", easyRun, "За бажанням", optional = true),
                ),
            ),
        ),
    )

    public val ALL: List<Plan> = listOf(A, B, C, D, E)

    public fun byId(id: String): Plan? = ALL.firstOrNull { it.id == id }
}
