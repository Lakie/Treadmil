package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramSegment
import io.github.lakie.treadmill.console.RampPolicy
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.SegmentLength
import java.util.Locale

/** Варіант виконання для запису: оригінал чи адаптація (`variant=adapted`). */
public enum class Variant(public val code: String, public val uk: String) {
    ORIGINAL("original", "оригінал"),
    ADAPTED("adapted", "адаптовано"),
    ;

    public companion object {
        public fun parse(code: String?): Variant = entries.firstOrNull { it.code == code } ?: ORIGINAL
    }
}

/** Що й чому змінено відносно плану тренування. */
public data class Adaptation(val segmentIndex: Int, val text: String, val hardware: Boolean)

/** Результат підготовки тренування до запуску. */
public sealed class Resolution {
    /** Бракує особистих швидкостей — спершу задати їх (J, M, H, T — лише для тренувань з ними). */
    public data class NeedsSpeeds(val workout: Workout, val missing: List<SpeedRef>) : Resolution()

    /**
     * Готово: [program] — для наявного рушія (цілі вже обрізані лімітами профілю й доріжки).
     * [originalUnavailable] — доріжка фізично не дає виконати оригінал (FIX чи нахил понад межу).
     */
    public data class Ready(
        val workout: Workout,
        val program: Program,
        val variant: Variant,
        val adaptations: List<Adaptation>,
        val originalUnavailable: Boolean,
        /** Відрізки, де розгін забирає понад половину часу (HIIT на повільній доріжці). */
        val rampWarnings: List<String>,
        val choice: SpeedRef?,
    ) : Resolution()
}

/**
 * Тренування бібліотеки → [Program] наявного рушія.
 * - Швидкість `speedRef` — особиста ([PersonalSpeeds]); FIX — точне значення, команда округлюється до 0,1 км/год.
 * - Кожна ціль обрізається лімітом профілю і межами доріжки. Обрізання — це адаптація
 *   ([Variant.ADAPTED]); якщо межа — сама доріжка, оригінал недоступний.
 * - L0 — підвищення лише з підтвердження людини. Переходи — плавні ([RampPolicy.LIBRARY]),
 *   попередження за [WARN_SECONDS] с до підвищення.
 */
public object WorkoutResolver {
    public const val WARN_SECONDS: Int = 10
    public const val PROGRAM_ID_PREFIX: String = "lib."

    /** Особисті швидкості, потрібні тренуванню з вибором робочої швидкості. */
    public fun refsFor(workout: Workout, choice: SpeedRef?): List<SpeedRef> =
        workout.segments.mapNotNull { s -> refOf(workout, s, choice) }.distinct()

    private fun refOf(workout: Workout, s: WorkoutSegment, choice: SpeedRef?): SpeedRef? {
        val ref = s.ref ?: return null
        return if (choice != null && choice in workout.workChoice && s.type == SegmentKind.WORK) choice else ref
    }

    public fun resolve(
        workout: Workout,
        speeds: PersonalSpeeds,
        limits: ProfileLimits,
        choice: SpeedRef? = null,
        hrZone: IntRange? = null,
        hw: HardwareBounds = HardwareBounds.DEFAULT,
        ramp: RampPolicy = RampPolicy.LIBRARY,
    ): Resolution {
        val pick = choice?.takeIf { it in workout.workChoice } ?: workout.workChoice.firstOrNull()
        val missing = speeds.missing(workout, pick)
        if (missing.isNotEmpty()) return Resolution.NeedsSpeeds(workout, missing)

        val maxSpeed = minOf(hw.maxSpeedTenths, limits.maxSpeedTenthsKmh ?: hw.maxSpeedTenths)
        val maxIncline = minOf(hw.maxInclinePct, limits.maxInclinePercent ?: hw.maxInclinePct)
        val adaptations = ArrayList<Adaptation>()
        var hardware = false
        val segments = workout.segments.mapIndexed { i, s ->
            val planned = when (val t = s.speed) {
                is SpeedTarget.Fixed -> t.tenths
                is SpeedTarget.Ref -> speeds[refOf(workout, s, pick)!!]!!
            }
            val speed = planned.coerceIn(hw.minSpeedTenths, maxSpeed.coerceAtLeast(hw.minSpeedTenths))
            if (speed != planned) {
                val hwLimit = planned > hw.maxSpeedTenths || planned < hw.minSpeedTenths
                hardware = hardware || hwLimit
                adaptations += Adaptation(i, "швидкість ${Format.speed(planned)} → ${Format.speed(speed)} км/год (${if (hwLimit) "межа доріжки" else "ліміт профілю"})", hwLimit)
            }
            val incline = s.inclinePct.coerceAtMost(maxIncline)
            if (incline != s.inclinePct) {
                val hwLimit = s.inclinePct > hw.maxInclinePct
                hardware = hardware || hwLimit
                adaptations += Adaptation(i, "нахил ${s.inclinePct} → $incline % (${if (hwLimit) "межа доріжки" else "ліміт профілю"})", hwLimit)
            }
            val hr = if (s.type == SegmentKind.WORK) s.targetHrBpm ?: hrZone?.takeIf { workout.workChoice.isNotEmpty() } else s.targetHrBpm
            val label = when (val sp = s.speed) {
                is SpeedTarget.Ref -> sp.ref.uk
                is SpeedTarget.Fixed -> "фіксована швидкість"
            }
            ProgramSegment(SegmentLength.Time(s.durationSec), speed, incline, s.type, hr, label)
        }
        val rampWarnings = ArrayList<String>()
        for (i in 1 until segments.size) {
            val a = segments[i - 1]
            val b = segments[i]
            val ms = ramp.durationMs(a.speedTenthsKmh, b.speedTenthsKmh, a.inclinePercent, b.inclinePercent)
            if (ms > b.length.amount * 1000L / 2) {
                rampWarnings += "${b.kind.label} ${b.length.amount} с: перехід ≈ ${ms / 1000} с — понад половину відрізка"
            }
        }
        val program = Program(
            id = PROGRAM_ID_PREFIX + workout.id,
            name = workout.nameUk,
            description = workout.goal.ifEmpty { "${workout.category.uk}, ${workout.level.name}" },
            segments = segments,
            builtIn = true,
            ramp = ramp,
            warnBeforeIncreaseSeconds = WARN_SECONDS,
            confirmIncreases = workout.level == Level.L0,
        )
        return Resolution.Ready(
            workout = workout,
            program = program,
            variant = if (adaptations.isEmpty()) Variant.ORIGINAL else Variant.ADAPTED,
            adaptations = adaptations,
            originalUnavailable = hardware,
            rampWarnings = rampWarnings,
            choice = pick,
        )
    }

    /** Ціль FIX у точних одиницях для показу: «4,828 км/год (3 mph)»; команда — до 0,1. */
    public fun fixedLabel(t: SpeedTarget.Fixed): String {
        val exact = String.format(Locale.ROOT, "%.3f", t.kmh).replace('.', ',')
        val mph = if (Math.abs(t.kmh - WorkoutCatalog.THREE_MPH_KMH) < 1e-9) " (3 mph)" else ""
        return "$exact км/год$mph, команда ${Format.speed(t.tenths)}"
    }
}
