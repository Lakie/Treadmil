package io.github.lakie.treadmill.console.ghost

import io.github.lakie.treadmill.console.Sample

/**
 * Траєкторія «привида» — попереднього тренування: дистанція від часу активного руху
 * (`docs/dev/ghost-runner.md`). Будується з посекундних семплів `workout_sample` (власні
 * лічильники сесії: час руху й дистанція не скидаються переповненням доріжки).
 *
 * Лише дані: нічого не шле на доріжку.
 */
public class GhostTrack private constructor(
    /** Секунди руху, зростають строго. */
    private val seconds: IntArray,
    /** Метри, не спадають. */
    private val meters: IntArray,
) {
    /** Тривалість привида, с (останній семпл). */
    public val durationSeconds: Int get() = seconds.last()

    /** Повна дистанція привида, м. */
    public val distanceMeters: Int get() = meters.last()

    /** Позиція привида на секунді руху [t] (лінійна інтерполяція); після фінішу — фінішна дистанція. */
    public fun distanceAt(t: Double): Double {
        if (t <= seconds[0]) return if (seconds[0] <= 0) meters[0].toDouble() else meters[0] * (t.coerceAtLeast(0.0) / seconds[0])
        if (t >= seconds.last()) return meters.last().toDouble()
        val i = upper(t)
        val s0 = seconds[i - 1]
        val s1 = seconds[i]
        val f = (t - s0) / (s1 - s0)
        return meters[i - 1] + (meters[i] - meters[i - 1]) * f
    }

    /** Секунда руху, на якій привид пройшов [d] м (інтерполяція), або null — не дійшов. */
    public fun timeAt(d: Double): Double? {
        if (d > meters.last()) return null
        if (d <= 0) return 0.0
        var i = 0
        while (i < meters.size && meters[i] < d) i++
        if (i == 0) return seconds[0] * (d / meters[0].coerceAtLeast(1))
        val m0 = meters[i - 1]
        val m1 = meters[i]
        val f = if (m1 == m0) 0.0 else (d - m0) / (m1 - m0)
        return seconds[i - 1] + (seconds[i] - seconds[i - 1]) * f
    }

    private fun upper(t: Double): Int {
        var lo = 0
        var hi = seconds.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (seconds[mid] <= t) lo = mid + 1 else hi = mid
        }
        return lo
    }

    public companion object {
        /**
         * Траєкторія з семплів або null, якщо дистанції немає (записи до етапу 5) чи замало точок.
         * Семпли з тією самою секундою й «назад» відкидаються; дистанція не спадає.
         */
        public fun of(samples: List<Sample>): GhostTrack? {
            val s = ArrayList<Int>()
            val m = ArrayList<Int>()
            for (x in samples.sortedBy { it.second }) {
                val d = x.distanceMeters ?: continue
                if (x.second < 0 || (s.isNotEmpty() && x.second <= s.last())) continue
                s += x.second
                m += maxOf(d, m.lastOrNull() ?: 0)
            }
            if (s.size < 2 || m.last() <= 0) return null
            return GhostTrack(s.toIntArray(), m.toIntArray())
        }
    }
}
