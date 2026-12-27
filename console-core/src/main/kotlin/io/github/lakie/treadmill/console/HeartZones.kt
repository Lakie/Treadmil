package io.github.lakie.treadmill.console

import kotlin.math.roundToInt

/** Зона пульсу (колір + номер + назва — ніколи лише колір). */
public data class HeartZone(val number: Int, val name: String, val color: Int)

/** Зони за % від максимального пульсу (специфікація, розділ 7). */
public object HeartZones {
    public val ZONES: List<HeartZone> = listOf(
        HeartZone(1, "відновлення", 0xFF8FA3B8.toInt()),
        HeartZone(2, "легка", 0xFF4DA3FF.toInt()),
        HeartZone(3, "аеробна", 0xFF3DDC84.toInt()),
        HeartZone(4, "темпова", 0xFFFFA53D.toInt()),
        HeartZone(5, "максимум", 0xFFFF5257.toInt()),
    )

    public const val DEFAULT_MAX_HR: Int = 190

    /** 208 − 0,7 × вік (Tanaka); без віку — [DEFAULT_MAX_HR]. */
    public fun maxHeartRate(age: Int?, override: Int? = null): Int =
        override?.takeIf { it in 100..240 } ?: age?.takeIf { it in 5..110 }?.let { (208 - 0.7 * it).roundToInt() } ?: DEFAULT_MAX_HR

    /** null, якщо пульсу немає. */
    public fun zoneOf(bpm: Int, maxHr: Int): HeartZone? {
        if (bpm <= 0 || maxHr <= 0) return null
        val pct = bpm * 100 / maxHr
        val index = when {
            pct < 60 -> 0
            pct < 70 -> 1
            pct < 80 -> 2
            pct < 90 -> 3
            else -> 4
        }
        return ZONES[index]
    }
}
