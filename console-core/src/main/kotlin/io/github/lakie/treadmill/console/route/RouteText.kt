package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.Program
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Тексти екрана «Маршрути» (у `:console-core`, щоб перевіряти на JVM). */
public object RouteText {
    /** «12,4 км · ↑ 230 м · 1 год 05 хв» для рядка списку. */
    public fun summary(p: RouteProfile): String = buildString {
        append(RouteEngine.formatKm(p.totalMeters))
        if (p.hasElevation) append(" · ↑ ").append(p.ascentMeters.roundToInt()).append(" м")
        p.durationSeconds?.let { append(" · ").append(duration(it)) }
    }

    /** «1 год 05 хв» / «42 хв». */
    public fun duration(seconds: Double): String {
        val m = (seconds / 60).roundToLong().coerceAtLeast(0)
        return if (m >= 60) "${m / 60} год ${(m % 60).toString().padStart(2, '0')} хв" else "$m хв"
    }

    /**
     * Картка маршруту: найбільший нахил доріжки після ліміту і, якщо ліміт щось зрізав, —
     * «нахил обрізано лімітом». Без висот — «без висот: лише відео».
     */
    public fun inclineNote(p: RouteProfile, limitPercent: Int?): String {
        if (!p.hasElevation) return "У треку немає висот — нахил не змінюватиметься, лише відео"
        val raw = RouteProfile.clampIncline(p.maxGradePercent, null)
        val max = p.maxIncline(limitPercent)
        val clipped = p.clippedShare(limitPercent)
        return when {
            raw <= 0 -> "Маршрут рівний: нахил 0 %"
            max < raw -> "Найбільший нахил $max % — нахил обрізано лімітом профілю на ${(clipped * 100).roundToInt()} % маршруту"
            p.maxGradePercent >= Program.MAX_INCLINE + 0.5 -> "Найбільший нахил $max % — крутіше доріжка не вміє"
            else -> "Найбільший нахил $max %"
        }
    }

    /** «Попереду підйом 5 % через 200 м» або null. */
    public fun climbAhead(c: ClimbAhead?, limitPercent: Int?): String? {
        if (c == null) return null
        val m = maxOf(50, (c.inMeters / 50).roundToInt() * 50)
        val shown = RouteProfile.clampIncline(c.peakIncline.toDouble(), limitPercent)
        return "Попереду підйом $shown % через $m м" + if (shown < c.peakIncline) " (обрізано лімітом)" else ""
    }

    /** «Пройдено 2,3 км · залишилось 5,1 км». */
    public fun progress(s: RouteStatus): String = "Пройдено ${RouteEngine.formatKm(s.distanceMeters)} · залишилось ${RouteEngine.formatKm(s.remainingMeters)}"

    /** «Відео ×1,25» / «Відео ×1 (без зміни швидкості)». */
    public fun rate(rate: Double, mode: RateMode): String {
        if (mode == RateMode.DISCRETE) return "Відео ×1 (пауза й перемотування)"
        val r = (rate * 100).roundToInt()
        val text = if (r % 100 == 0) "${r / 100}" else if (r % 10 == 0) "${r / 100},${(r % 100) / 10}" else "${r / 100},${(r % 100).toString().padStart(2, '0')}"
        return "Відео ×$text"
    }
}
