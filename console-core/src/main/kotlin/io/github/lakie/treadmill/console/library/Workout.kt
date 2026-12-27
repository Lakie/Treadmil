package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.SegmentKind

/** Категорії каталогу (специфікація, розділ 2). */
public enum class Category(public val code: String, public val uk: String, public val en: String) {
    GETTING_STARTED("getting_started", "Початок тренувань", "Getting Started"),
    WALKING("walking", "Ходьба", "Walking"),
    INCLINE("incline", "Ходьба під нахилом", "Incline Walking"),
    RUN_WALK("run_walk", "Біг і ходьба", "Run & Walk"),
    ENDURANCE("endurance", "Витривалість", "Endurance"),
    INTERVALS("intervals", "Інтервали", "Intervals"),
    RECOVERY("recovery", "Відновлення", "Recovery"),
    PROTOCOLS("protocols", "Відомі протоколи", "Protocols"),
    PLANS("plans", "Плани тренувань", "Training Plans"),
}

/** Рекомендований досвід, а не медичний допуск. Порівнюються за порядком. */
public enum class Level(public val uk: String) {
    L0("адаптація"),
    L1("початківець"),
    L2("підготовлений початківець"),
    L3("середній"),
    L4("високий"),
    ;

    public val code: String get() = name

    public companion object {
        public fun parse(code: String?): Level? = entries.firstOrNull { it.name == code }
    }
}

/** Звідки тренування: авторський шаблон продукту, відомий протокол чи його домашня адаптація. */
public enum class Origin(public val code: String) {
    PRODUCT_TEMPLATE("product_template"),
    PROTOCOL("protocol"),
    ADAPTED("adapted"),
}

/** Ходьба чи біг (`requiredModes` специфікації). */
public enum class Mode(public val uk: String) {
    WALK("ходьба"),
    RUN("біг"),
}

/**
 * Відносне цільове зусилля (розділ 3.1). Швидкість кожного — особиста, на профіль
 * ([PersonalSpeeds]); [exampleTenths] — лише підказка для первинного налаштування.
 * [basic] — E, W, B налаштовуються окремо; J, M, H, T — лише коли обрано тренування з ними.
 */
public enum class SpeedRef(
    public val uk: String,
    public val rpe: String,
    public val talk: String,
    public val exampleTenths: Int?,
    public val basic: Boolean,
) {
    E("дуже легка ходьба", "1–2", "можна вільно говорити", 25, true),
    W("комфортна ходьба", "2–3", "можна говорити довгими фразами", 35, true),
    B("енергійна ходьба", "4–5", "дихання частіше, розмова зберігається", 45, true),
    J("легкий біг підтюпцем", "3–5", "можна говорити реченнями", null, false),
    M("помірний біг", "5–6", "можна говорити, співати важко", null, false),
    H("високоінтенсивний відрізок", "7–8", "лише короткі фрази", null, false),
    T("темповий біг", "6–7", "говорити довго важко", null, false),
}

/** Ціль швидкості сегмента: особиста за [SpeedRef] або фіксована (FIX), км/год у точних одиницях. */
public sealed class SpeedTarget {
    public data class Ref(val ref: SpeedRef) : SpeedTarget()

    public data class Fixed(val kmh: Double) : SpeedTarget() {
        /** Команда — до кроку доріжки 0,1 км/год, округлення до найближчого. */
        val tenths: Int get() = Math.round(kmh * 10).toInt()
    }
}

/** Один сегмент розгорнутого масиву — єдине джерело істини для профілю й тривалості. */
public data class WorkoutSegment(
    val type: SegmentKind,
    val durationSec: Int,
    val speed: SpeedTarget,
    val inclinePct: Int,
    /** Необов'язкова ціль пульсу (`targetHrRangeBpm`). Пульс ніколи не підвищує навантаження сам. */
    val targetHrBpm: IntRange? = null,
) {
    init {
        require(durationSec > 0) { "сегмент без тривалості" }
        require(inclinePct >= 0) { "від'ємний нахил" }
    }

    val ref: SpeedRef? get() = (speed as? SpeedTarget.Ref)?.ref
}

/** Крок опису: сегмент або повтор групи сегментів (`[..]×n`, останній елемент входить у повтор). */
public sealed class WorkoutStep {
    public data class One(val segment: WorkoutSegment) : WorkoutStep()

    public data class Repeat(val times: Int, val steps: List<WorkoutStep>) : WorkoutStep() {
        init {
            require(times > 0 && steps.isNotEmpty()) { "порожній повтор" }
        }
    }
}

/**
 * Тренування бібліотеки (розділ 8 специфікації). [steps] — як у таблиці, з повторами;
 * [segments] — розгорнутий масив (WU, робоча частина, CD).
 *
 * @property declaredSeconds загальна тривалість з таблиці специфікації; тест звіряє її з [totalSeconds].
 * @property workChoice для `aerobic_base`: швидкість робочої частини обирається до старту (W або J).
 * @property planOnly додатковий ID плану (не входить у 28 базових, але запускається з плану й каталогу).
 */
public data class Workout(
    val id: String,
    val version: Int,
    val nameUk: String,
    val nameEn: String,
    val category: Category,
    val level: Level,
    val maxLevel: Level,
    val origin: Origin,
    val modes: Set<Mode>,
    val steps: List<WorkoutStep>,
    val declaredSeconds: Int,
    val goal: String = "",
    val note: String = "",
    val workChoice: List<SpeedRef> = emptyList(),
    val planOnly: Boolean = false,
    /** Додаткові категорії каталогу (наприклад, «Відомі протоколи» для 12-3-30, IWT, 4×4). */
    val extraCategories: Set<Category> = emptySet(),
) {
    init {
        require(ID.matches(id)) { "id «$id»" }
        require(steps.isNotEmpty()) { "$id: без сегментів" }
        require(maxLevel >= level) { "$id: рівні" }
    }

    val segments: List<WorkoutSegment> by lazy { expand(steps) }

    public fun inCategory(c: Category): Boolean = category == c || c in extraCategories

    val totalSeconds: Int get() = segments.sumOf { it.durationSec }

    /** Робоче ядро: усе, крім розминки й заминки. */
    val coreSeconds: Int get() = segments.filter { it.type != SegmentKind.WARMUP && it.type != SegmentKind.COOLDOWN }.sumOf { it.durationSec }

    val maxInclinePct: Int get() = segments.maxOf { it.inclinePct }

    /** Особисті швидкості, потрібні тренуванню (без урахування [workChoice]). */
    val speedRefs: Set<SpeedRef> get() = segments.mapNotNullTo(LinkedHashSet()) { it.ref }

    val hasFixedSpeed: Boolean get() = segments.any { it.speed is SpeedTarget.Fixed }

    public companion object {
        private val ID = Regex("[a-z0-9_]+")

        public fun expand(steps: List<WorkoutStep>): List<WorkoutSegment> = buildList {
            for (s in steps) {
                when (s) {
                    is WorkoutStep.One -> add(s.segment)
                    is WorkoutStep.Repeat -> repeat(s.times) { addAll(expand(s.steps)) }
                }
            }
        }
    }
}
