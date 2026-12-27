package io.github.lakie.treadmill.export

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Час і числа у файлах — незалежно від локалі й часового поясу пристрою. Без `java.time`
 * (на API 23 його немає) і без `String.format` (локаль: «5,0» замість «5.0», арабські цифри).
 */
public object ExportText {
    private const val MS_PER_DAY = 86_400_000L

    /** ISO 8601 у UTC з точністю до секунди: `2026-12-27T07:30:05Z`. */
    public fun isoUtc(epochMillis: Long): String {
        val (date, secondsOfDay) = civil(epochMillis, 0)
        return date + "T" + clock(secondsOfDay, ":") + "Z"
    }

    /**
     * Місцеві дата й час для назви файлу: `2026-12-27_0730`.
     *
     * @param utcOffsetMillis зсув поясу на цей момент (`TimeZone.getOffset(epochMillis)`), з літнім часом.
     */
    public fun localStamp(epochMillis: Long, utcOffsetMillis: Int): String {
        val (date, secondsOfDay) = civil(epochMillis, utcOffsetMillis)
        return date + "_" + clock(secondsOfDay, "").substring(0, 4)
    }

    /** Число з фіксованою кількістю знаків після крапки: `fixed(5.0, 1) = "5.0"`, `fixed(-0.04, 1) = "0.0"`. */
    public fun fixed(value: Double, decimals: Int): String {
        require(decimals in 0..6) { "decimals $decimals" }
        require(!value.isNaN() && !value.isInfinite()) { "value $value" }
        var scale = 1L
        repeat(decimals) { scale *= 10 }
        val scaled = (value * scale).roundToLong()
        val sign = if (scaled < 0) "-" else ""
        val a = abs(scaled)
        val whole = (a / scale).toString()
        if (decimals == 0) return sign + whole
        val frac = (a % scale).toString().padStart(decimals, '0')
        return "$sign$whole.$frac"
    }

    /** `(yyyy-MM-dd, секунда доби)` для моменту зі зсувом поясу. */
    private fun civil(epochMillis: Long, utcOffsetMillis: Int): Pair<String, Int> {
        require(epochMillis >= 0) { "epochMillis < 0" }
        val local = epochMillis + utcOffsetMillis
        val days = floorDiv(local, MS_PER_DAY)
        val secondsOfDay = ((local - days * MS_PER_DAY) / 1000).toInt()
        // Алгоритм «days from civil» (H. Hinnant), пролептичний григоріанський календар.
        val z = days + 719_468
        val era = floorDiv(z, 146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = if (mp < 10) mp + 3 else mp - 9
        val year = yoe + era * 400 + if (month <= 2) 1 else 0
        return "${pad(year, 4)}-${pad(month, 2)}-${pad(day, 2)}" to secondsOfDay
    }

    private fun clock(secondsOfDay: Int, sep: String): String =
        pad((secondsOfDay / 3600).toLong(), 2) + sep + pad((secondsOfDay / 60 % 60).toLong(), 2) + sep + pad((secondsOfDay % 60).toLong(), 2)

    /** `Math.floorDiv` з'явився лише в API 24. */
    private fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        return if ((a % b != 0L) && ((a < 0) != (b < 0))) q - 1 else q
    }

    private fun pad(v: Long, width: Int): String = v.toString().padStart(width, '0')
}
