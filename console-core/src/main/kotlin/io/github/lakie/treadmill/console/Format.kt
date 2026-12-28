package io.github.lakie.treadmill.console

import kotlin.math.roundToInt

/** Форматування за специфікацією Юксі (розділ 7): десяткова кома, `мм:сс`, після години — `г:мм:сс`. */
public object Format {
    /** 60 → «6,0». */
    public fun speed(tenthsKmh: Int): String {
        val v = tenthsKmh.coerceAtLeast(0)
        return "${v / 10},${v % 10}"
    }

    /** 1874 м → «1,87». */
    public fun distanceKm(meters: Int): String {
        val hundredths = (meters.coerceAtLeast(0) + 5) / 10
        return "${hundredths / 100},${(hundredths % 100).toString().padStart(2, '0')}"
    }

    /** Те саме з «≈», коли дистанцію рахує планшет (пульт R804 її не дає): 36 м → «≈0,04». */
    public fun distanceKm(meters: Int, estimated: Boolean): String = (if (estimated) "≈" else "") + distanceKm(meters)

    /** 1122 → «18:42»; 3725 → «1:02:05». */
    public fun duration(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "$h:${two(m)}:${two(sec)}" else "${two(m)}:${two(sec)}"
    }

    /** Темп хв/км зі швидкості: 60 (6,0 км/год) → «10:00»; на місці — «—». */
    public fun pace(tenthsKmh: Int): String {
        if (tenthsKmh < MIN_PACE_SPEED) return "—"
        val secondsPerKm = (36_000.0 / tenthsKmh).roundToInt()
        return "${secondsPerKm / 60}:${two(secondsPerKm % 60)}"
    }

    /** Пульс або «—», якщо рук на ручках немає. */
    public fun heartRate(bpm: Int): String = if (bpm > 0) bpm.toString() else "—"

    private fun two(v: Int) = v.toString().padStart(2, '0')

    /** Повільніше за 1,0 км/год темп не показуємо (60 хв/км нікому не цікаві). */
    private const val MIN_PACE_SPEED = 10
}
