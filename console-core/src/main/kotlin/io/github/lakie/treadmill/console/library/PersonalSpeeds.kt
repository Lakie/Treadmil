package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProfileLimits

/**
 * Межі доріжки для бібліотеки. За замовчуванням — `TreadmillLimits.DEFAULT` (1,0–22,0 км/год,
 * 0–15 %), як і [Program]; фактичні межі нашої доріжки ще не виміряні (`known-debt.md`).
 */
public data class HardwareBounds(val minSpeedTenths: Int, val maxSpeedTenths: Int, val maxInclinePct: Int) {
    public companion object {
        public val DEFAULT: HardwareBounds = HardwareBounds(Program.MIN_SPEED_TENTHS, Program.MAX_SPEED_TENTHS, Program.MAX_INCLINE)
    }
}

/** Діапазон, у якому можна задати особисту швидкість: доріжка ∩ ліміт профілю. */
public data class SpeedRange(val minTenths: Int, val maxTenths: Int) {
    public fun clamp(tenths: Int): Int = tenths.coerceIn(minTenths, maxTenths)

    public companion object {
        public fun of(limits: ProfileLimits, hw: HardwareBounds = HardwareBounds.DEFAULT): SpeedRange {
            val max = minOf(hw.maxSpeedTenths, limits.maxSpeedTenthsKmh ?: hw.maxSpeedTenths).coerceAtLeast(hw.minSpeedTenths)
            return SpeedRange(hw.minSpeedTenths, max)
        }
    }
}

/**
 * Особисті швидкості профілю E/W/B/J/M/H/T, десяті км/год. Немає значення — не задано: для E, W, B
 * екран пропонує приклад з [SpeedRef.exampleTenths]; J, M, H, T задаються лише при виборі
 * тренування з ними. Перед кожним запуском збережені значення показуються для підтвердження.
 */
public data class PersonalSpeeds(val tenths: Map<SpeedRef, Int> = emptyMap()) {
    public operator fun get(ref: SpeedRef): Int? = tenths[ref]

    public fun with(ref: SpeedRef, value: Int): PersonalSpeeds = PersonalSpeeds(tenths + (ref to value))

    /** Значення для показу: збережене або приклад (лише E/W/B). */
    public fun orExample(ref: SpeedRef): Int? = tenths[ref] ?: ref.exampleTenths

    /** Чого бракує тренуванню з урахуванням вибору робочої швидкості. */
    public fun missing(workout: Workout, choice: SpeedRef? = null): List<SpeedRef> =
        WorkoutResolver.refsFor(workout, choice).filter { tenths[it] == null }
}

/** Персональні налаштування бібліотеки для профілю. */
public data class LibrarySettings(
    val speeds: PersonalSpeeds = PersonalSpeeds(),
    /** Рівень досвіду; null — невідомий (рекомендуємо як L0). */
    val level: Level? = null,
    /** Власна зона пульсу (необов'язково): лише показ і підказки, не керування. */
    val hrZone: IntRange? = null,
)

/** Рекомендації каталогу (розділ 5 завдання, розділ 3.2 специфікації). */
public object Recommender {
    /** Найвищий нахил, що ще може бути в початкових рекомендаціях: 9–12 % приховані. */
    public const val MAX_INITIAL_INCLINE: Int = 8

    private val intenseRefs = setOf(SpeedRef.M, SpeedRef.H, SpeedRef.T)

    /** Не пропонується автоматично: високі нахили, швидкий біг, HIIT, 4×4, 12-3-30. */
    public fun autoAllowed(w: Workout): Boolean =
        !w.planOnly && w.maxInclinePct <= MAX_INITIAL_INCLINE && w.speedRefs.none { it in intenseRefs } && w.level < Level.L4

    public data class Suggestions(val workouts: List<Workout>, val plans: List<Plan>)

    /**
     * Невідомий рівень або L0 — «Перші кроки» і План A, а не інтервали чи 12-3-30.
     * Інакше — тренування не вище рівня людини з [autoAllowed] і плани за рівнем.
     */
    public fun suggest(level: Level?): Suggestions {
        if (level == null || level == Level.L0) {
            return Suggestions(
                listOf("start_12", "start_15", "start_20", "recovery_20").map(WorkoutCatalog::get),
                listOf(PlanCatalog.A),
            )
        }
        val workouts = WorkoutCatalog.BASE.filter { it.level <= level && autoAllowed(it) }
        val plans = when (level) {
            Level.L1 -> listOf(PlanCatalog.A, PlanCatalog.B)
            Level.L2 -> listOf(PlanCatalog.B, PlanCatalog.C, PlanCatalog.D)
            else -> listOf(PlanCatalog.B, PlanCatalog.C, PlanCatalog.D, PlanCatalog.E)
        }
        return Suggestions(workouts, plans)
    }
}
