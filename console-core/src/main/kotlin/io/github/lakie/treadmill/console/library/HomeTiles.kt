package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.ProfileLimits

/**
 * Плитки головного екрана «Ходьба / Підйом / Біг» — короткі запуски тренувань бібліотеки
 * (рішення замовника після UX-бага 1157: людина натиснула «Ходьба 4,0 км/год» і чекала програму).
 * Дотик плитки лише відкриває підтвердження швидкостей; старт — окремим дотиком «▶ Почати».
 *
 * Вибір із каталогу (docs/programs/workout-library.md, розділ «Плитки головного екрана»):
 * - «Ходьба» — `walk_30` «Базова ходьба»: 30 хв, 5 хв розминки на E, 20 хв на W, 5 хв заминки на E;
 *   рівень L1, без нахилу — найближче до колишньої плитки 4,0 км/год · 0 %.
 * - «Підйом» — `rolling_hills` «Пагорби»: 30 хв на W, нахил хвилями 1–4 % (не вище 8 % стартових
 *   рекомендацій), L2; розминка й заминка на E без нахилу.
 * - «Біг» — `steady_run` «Легкий рівномірний біг»: 30 хв, 20 хв на J між розминкою й заминкою на E,
 *   без M/H/T; J задається лише тут, тому без неї плитка просить задати швидкість.
 */
public object HomeTiles {
    public data class Tile(val title: String, val workoutId: String) {
        val workout: Workout get() = WorkoutCatalog.get(workoutId)
    }

    public val DEFAULTS: List<Tile> = listOf(
        Tile("Ходьба", "walk_30"),
        Tile("Підйом", "rolling_hills"),
        Tile("Біг", "steady_run"),
    )

    /**
     * Що показати на плитці для профілю: тривалість, діапазон швидкостей і найбільший нахил —
     * з особистих швидкостей і обрізані лімітами профілю. [missing] — яких швидкостей бракує.
     */
    public data class Summary(
        val tile: Tile,
        val minutes: Int,
        val speedRange: IntRange?,
        val maxIncline: Int,
        val missing: List<SpeedRef>,
    ) {
        /** «30 хв · 4,0–5,5 км/год · 0 %» або «30 хв · до 4 % · задайте швидкість J». */
        val line: String
            get() {
                val incline = if (maxIncline > 0) "до $maxIncline %" else "0 %"
                val r = speedRange ?: return "$minutes хв · $incline · задайте швидкість ${missing.joinToString(", ") { it.name }}"
                val speed = if (r.first == r.last) Format.speed(r.first) else "${Format.speed(r.first)}–${Format.speed(r.last)}"
                return "$minutes хв · $speed км/год · $incline"
            }
    }

    public fun summary(tile: Tile, speeds: PersonalSpeeds, limits: ProfileLimits): Summary {
        val w = tile.workout
        val minutes = w.totalSeconds / 60
        return when (val r = WorkoutResolver.resolve(w, speeds, limits)) {
            is Resolution.Ready -> {
                val seg = r.program.segments
                Summary(tile, minutes, seg.minOf { it.speedTenthsKmh }..seg.maxOf { it.speedTenthsKmh }, seg.maxOf { it.inclinePercent }, emptyList())
            }
            is Resolution.NeedsSpeeds -> {
                val incline = limits.maxInclinePercent?.let { minOf(it, w.maxInclinePct) } ?: w.maxInclinePct
                Summary(tile, minutes, null, incline, r.missing)
            }
        }
    }
}
