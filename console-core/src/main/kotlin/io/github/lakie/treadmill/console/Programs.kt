package io.github.lakie.treadmill.console

/** Довжина сегмента програми: за часом або за дистанцією. */
public sealed class SegmentLength {
    /** Секунди для [Time], метри для [Distance]. */
    public abstract val amount: Int

    public data class Time(val seconds: Int) : SegmentLength() {
        override val amount: Int get() = seconds
    }

    public data class Distance(val meters: Int) : SegmentLength() {
        override val amount: Int get() = meters
    }
}

/** Роль сегмента — лише підпис і колір на графіку. */
public enum class SegmentKind(public val label: String) {
    WARMUP("Розминка"),
    WORK("Робота"),
    RECOVERY("Відпочинок"),
    COOLDOWN("Заминка"),
}

/** Сегмент програми: скільки (час чи дистанція) і з якою ціллю швидкості й нахилу. */
public data class ProgramSegment(
    val length: SegmentLength,
    val speedTenthsKmh: Int,
    val inclinePercent: Int,
    val kind: SegmentKind = SegmentKind.WORK,
    /** Необов'язкова ціль пульсу: без свіжого пульсу рушій не підвищує навантаження на цей сегмент. */
    val targetHrBpm: IntRange? = null,
    /** Назва інтенсивності для людини й голосу («енергійна ходьба»); null — за типом сегмента. */
    val label: String? = null,
) {
    /** Тривалість для графіка й оцінки: сегмент за дистанцією — за його цільовою швидкістю. */
    val estimatedSeconds: Int
        get() = when (length) {
            is SegmentLength.Time -> length.seconds
            // v, м/с = десяті км/год ÷ 36
            is SegmentLength.Distance -> (length.meters * 36 + speedTenthsKmh - 1) / speedTenthsKmh
        }
}

/**
 * Програма тренування — послідовність сегментів. Вбудовані — [BuiltInPrograms]; власні програми
 * користувача пізніше матимуть ту саму модель ([builtIn] = false).
 *
 * Програма **не має кроку «стоп»**: останній сегмент — заминка, після неї полотно їде далі з
 * цією швидкістю, доки людина не натисне «Стоп» (інваріант Р1, `ProgramEngine`).
 */
public data class Program(
    val id: String,
    val name: String,
    val description: String,
    val segments: List<ProgramSegment>,
    val builtIn: Boolean = false,
    /** Плавні переходи між сегментами (бібліотека тренувань); null — одна команда на межі. */
    val ramp: RampPolicy? = null,
    /** За скільки секунд до підвищення навантаження попереджати (0 — не попереджати). */
    val warnBeforeIncreaseSeconds: Int = 0,
    /** Підвищення лише з підтвердження людини (L0): без нього рушій лишає поточну ціль. */
    val confirmIncreases: Boolean = false,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank()) { "програма без id чи назви" }
        require(segments.isNotEmpty() && segments.size <= MAX_SEGMENTS) { "програма «$name»: ${segments.size} сегментів" }
        segments.forEachIndexed { i, s ->
            require(s.length.amount > 0) { "програма «$name», сегмент $i: нульова довжина" }
            require(s.speedTenthsKmh in MIN_SPEED_TENTHS..MAX_SPEED_TENTHS) { "програма «$name», сегмент $i: швидкість ${s.speedTenthsKmh}" }
            require(s.inclinePercent in 0..MAX_INCLINE) { "програма «$name», сегмент $i: нахил ${s.inclinePercent}" }
        }
    }

    val estimatedSeconds: Int get() = segments.sumOf { it.estimatedSeconds }
    val maxSpeedTenthsKmh: Int get() = segments.maxOf { it.speedTenthsKmh }
    val maxInclinePercent: Int get() = segments.maxOf { it.inclinePercent }

    public companion object {
        /** Межі доріжки (як `TreadmillLimits.DEFAULT`): 1,0–22,0 км/год, 0–15 %. */
        public const val MIN_SPEED_TENTHS: Int = 10
        public const val MAX_SPEED_TENTHS: Int = 220
        public const val MAX_INCLINE: Int = 15
        public const val MAX_SEGMENTS: Int = 200
    }
}

/**
 * Плавний перехід: команда змінює швидкість не більш ніж на [speedStepTenths] і нахил не більш ніж
 * на [inclineStep] за раз, з паузою [intervalMs] між кроками. Час переходу входить у сегмент.
 */
public data class RampPolicy(val speedStepTenths: Int, val inclineStep: Int, val intervalMs: Long) {
    init {
        require(speedStepTenths > 0 && inclineStep > 0 && intervalMs > 0) { "крок переходу" }
    }

    /** Скільки мс займе перехід між двома цілями. */
    public fun durationMs(fromSpeed: Int, toSpeed: Int, fromIncline: Int, toIncline: Int): Long {
        fun steps(d: Int, step: Int) = (Math.abs(d) + step - 1) / step
        return maxOf(steps(toSpeed - fromSpeed, speedStepTenths), steps(toIncline - fromIncline, inclineStep)) * intervalMs
    }

    public companion object {
        /** Бібліотека: ≤ 1,0 км/год і ≤ 1 % за крок, крок раз на 2 с (≈ 0,5 км/год/с). */
        public val LIBRARY: RampPolicy = RampPolicy(speedStepTenths = 10, inclineStep = 1, intervalMs = 2_000)
    }
}

/** Ціль сегмента з урахуванням лімітів профілю (обрізаємо, а не відмовляємо). */
public object ProgramTargets {
    public fun speed(segment: ProgramSegment, limits: ProfileLimits): Int =
        limits.maxSpeedTenthsKmh?.let { minOf(segment.speedTenthsKmh, it) } ?: segment.speedTenthsKmh

    public fun incline(segment: ProgramSegment, limits: ProfileLimits): Int =
        limits.maxInclinePercent?.let { minOf(segment.inclinePercent, it) } ?: segment.inclinePercent
}

/**
 * Вбудовані програми. Обмеження замовника для першої версії: швидкість ≤ 10 км/год, нахил ≤ 10 %.
 * Кожна починається розминкою і закінчується заминкою на кроці (≤ 4,5 км/год, 0 %).
 */
public object BuiltInPrograms {
    public const val MAX_SPEED_TENTHS: Int = 100
    public const val MAX_INCLINE: Int = 10

    private fun mins(m: Int) = SegmentLength.Time(m * 60)
    private fun seg(minutes: Int, speed: Int, incline: Int, kind: SegmentKind = SegmentKind.WORK) =
        ProgramSegment(mins(minutes), speed, incline, kind)

    public val INTERVALS: Program = Program(
        id = "intervals_1_1",
        name = "Інтервали 1/1",
        description = "Хвилина швидко — хвилина спокійно, 8 разів",
        segments = buildList {
            add(seg(5, 50, 1, SegmentKind.WARMUP))
            repeat(8) {
                add(seg(1, 90, 1))
                add(seg(1, 55, 1, SegmentKind.RECOVERY))
            }
            add(seg(4, 40, 0, SegmentKind.COOLDOWN))
        },
        builtIn = true,
    )

    public val HILLS: Program = Program(
        id = "hills",
        name = "Пагорби",
        description = "Підйоми на кроці",
        segments = listOf(
            seg(5, 50, 0, SegmentKind.WARMUP),
            seg(3, 55, 4),
            seg(3, 55, 7),
            seg(2, 50, 10),
            seg(2, 55, 2, SegmentKind.RECOVERY),
            seg(3, 55, 5),
            seg(3, 55, 8),
            seg(2, 50, 10),
            seg(3, 55, 3, SegmentKind.RECOVERY),
            seg(4, 40, 0, SegmentKind.COOLDOWN),
        ),
        builtIn = true,
    )

    public val WALK_30: Program = Program(
        id = "walk_30",
        name = "Ходьба 30 хв",
        description = "Рівна швидка ходьба",
        segments = listOf(
            seg(3, 40, 0, SegmentKind.WARMUP),
            seg(24, 55, 1),
            seg(3, 40, 0, SegmentKind.COOLDOWN),
        ),
        builtIn = true,
    )

    public val FAT_BURN: Program = Program(
        id = "fat_burn",
        name = "Жироспалювання",
        description = "Довго в помірному темпі з нахилом",
        segments = buildList {
            add(seg(5, 50, 1, SegmentKind.WARMUP))
            repeat(6) {
                add(seg(4, 60, 5))
                add(seg(1, 65, 7))
            }
            add(seg(5, 45, 0, SegmentKind.COOLDOWN))
        },
        builtIn = true,
    )

    public val ALL: List<Program> = listOf(INTERVALS, HILLS, WALK_30, FAT_BURN)

    public fun byId(id: String): Program? = ALL.firstOrNull { it.id == id }
}

/** Геометрія графіка цілей програми (вкладка «Програма», список «Програми»), у частках 0..1. */
public object ProgramChart {
    public data class Bar(val start: Float, val end: Float, val speed: Float, val incline: Float, val kind: SegmentKind)

    /** Нижня межа шкали швидкості: повільна програма не малюється на всю висоту. */
    private const val MIN_SCALE_TENTHS = 60

    /** Смуги сегментів: x — за оцінкою тривалості, висота — ціль після лімітів профілю. */
    public fun bars(program: Program, limits: ProfileLimits): List<Bar> {
        val total = program.estimatedSeconds.toFloat()
        val scale = maxOf(MIN_SCALE_TENTHS, program.segments.maxOf { ProgramTargets.speed(it, limits) }).toFloat()
        var at = 0
        return program.segments.map { s ->
            val start = at / total
            at += s.estimatedSeconds
            Bar(start, at / total, ProgramTargets.speed(s, limits) / scale, ProgramTargets.incline(s, limits) / Program.MAX_INCLINE.toFloat(), s.kind)
        }
    }

    /** Де зараз програма на осі x. */
    public fun position(status: ProgramStatus): Float {
        val p = status.program ?: return 0f
        return (status.elapsedEstimateSeconds.toFloat() / p.estimatedSeconds).coerceIn(0f, 1f)
    }
}
